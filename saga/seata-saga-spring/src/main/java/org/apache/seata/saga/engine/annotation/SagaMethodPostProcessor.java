/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.seata.saga.engine.annotation;

import org.aopalliance.intercept.MethodInterceptor;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Bind one immutable definition per entry method, then dispatch each invocation to the state machine. */
final class SagaMethodPostProcessor implements InstantiationAwareBeanPostProcessor, BeanFactoryAware {
    private final Map<Class<?>, Map<Method, Saga>> entriesByType = new ConcurrentHashMap<>();
    private BeanFactory beanFactory;

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    @Override
    public Object postProcessBeforeInstantiation(Class<?> beanClass, String beanName) {
        // Reject constructor calls before the first side effect when Spring knows the concrete class.
        if (!Modifier.isAbstract(beanClass.getModifiers())) {
            entriesByType.computeIfAbsent(beanClass, SagaMethodPostProcessor::inspect);
        }
        return null;
    }

    @Override
    public boolean postProcessAfterInstantiation(Object bean, String beanName) {
        // A factory may have declared only an interface. Check the actual class before init callbacks.
        entriesByType.computeIfAbsent(beanType(bean), SagaMethodPostProcessor::inspect);
        return true;
    }

    private static Class<?> beanType(Object bean) {
        // An ordinary TargetClassAware may describe another object and still be awaiting injection.
        return AopUtils.isAopProxy(bean) ? AopUtils.getTargetClass(bean) : bean.getClass();
    }

    private static Map<Method, Saga> inspect(Class<?> type) {
        Map<Method, Saga> entries = new LinkedHashMap<>();
        ReflectionUtils.doWithMethods(
                type,
                method -> {
                    Saga saga = AnnotatedElementUtils.findMergedAnnotation(method, Saga.class);
                    if (saga == null) {
                        return;
                    }
                    int modifiers = method.getModifiers();
                    if (Modifier.isFinal(type.getModifiers())
                            || method.getDeclaringClass() != type
                            || !Modifier.isPublic(modifiers)
                            || Modifier.isFinal(modifiers)
                            || Modifier.isStatic(modifiers)
                            || Modifier.isSynchronized(modifiers)
                            || method.getReturnType() != void.class
                            || method.getParameterCount() != 1
                            || method.getParameterTypes()[0].isPrimitive()) {
                        throw new IllegalArgumentException(
                                "Expected a proxyable public void @Saga method with one request: " + method);
                    }
                    SagaMethodCompiler.requireSynchronous(method, type);
                    entries.put(method, saga);
                },
                ReflectionUtils.USER_DECLARED_METHODS);
        if (!entries.isEmpty()) {
            new InternalCallCheck(entries.keySet()).inspect(type);
        }
        return entries;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        Class<?> type = beanType(bean);
        Map<Method, Saga> entries = entriesByType.computeIfAbsent(type, SagaMethodPostProcessor::inspect);
        if (entries.isEmpty()) {
            return bean;
        }
        if (AopUtils.isAopProxy(bean)) {
            throw new IllegalArgumentException("Cannot compile @Saga on an already proxied bean: " + beanName);
        }

        SagaFactory factory = new SagaFactory(beanFactory.getBean(StateMachineEngine.class));
        Map<Method, Function<Object, StateMachineInstance>> flows = new LinkedHashMap<>();
        entries.forEach((method, saga) -> flows.put(
                method, SagaMethodCompiler.compile(factory, bean, method, saga, method.getParameterTypes()[0])));
        ProxyFactory proxy = new ProxyFactory(bean);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice((MethodInterceptor) invocation -> {
            Function<Object, StateMachineInstance> flow = flows.get(invocation.getMethod());
            if (flow == null) {
                return invocation.proceed();
            }
            // The original body describes these same calls. Running it again would duplicate every update.
            StateMachineInstance result = flow.apply(invocation.getArguments()[0]);
            if (result.isRunning()
                    || result.getStatus() != ExecutionStatus.SU
                    || result.getCompensationStatus() != null) {
                throw new SagaExecutionException(result);
            }
            return null;
        });
        return proxy.getProxy(type.getClassLoader());
    }

    /**
     * Ordinary method bodies run on the target, where calling a Saga entry would skip the proxy.
     * Reject calls with a matching owner and signature even if an alias might refer to another instance.
     */
    private static final class InternalCallCheck extends ClassVisitor {
        private final Set<String> signatures = new HashSet<>();
        private final Map<String, Class<?>> hierarchy = new LinkedHashMap<>();
        private String caller;

        InternalCallCheck(Set<Method> entries) {
            super(Opcodes.ASM7);
            entries.forEach(method -> signatures.add(method.getName() + Type.getMethodDescriptor(method)));
        }

        private void collect(Class<?> type) {
            if (type == null
                    || type == Object.class
                    || hierarchy.putIfAbsent(Type.getInternalName(type), type) != null) {
                return;
            }
            collect(type.getSuperclass());
            for (Class<?> contract : type.getInterfaces()) {
                collect(contract);
            }
        }

        void inspect(Class<?> type) {
            collect(type);
            hierarchy.forEach((owner, source) -> {
                caller = source.getName();
                try (InputStream input = source.getResourceAsStream("/" + owner + ".class")) {
                    if (input == null) {
                        throw new IllegalArgumentException("Missing class file for " + source);
                    }
                    new ClassReader(input).accept(this, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                } catch (IOException ex) {
                    throw new IllegalArgumentException("Cannot check @Saga calls in " + source, ex);
                }
            });
        }

        @Override
        public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
            return new MethodVisitor(Opcodes.ASM7) {
                @Override
                public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean isInterface) {
                    check(owner, method, desc);
                }

                @Override
                public void visitInvokeDynamicInsn(String method, String desc, Handle bootstrap, Object... args) {
                    // A bound method reference such as this::placeOrder also captures the raw target.
                    for (Object arg : args) {
                        if (arg instanceof Handle) {
                            Handle handle = (Handle) arg;
                            check(handle.getOwner(), handle.getName(), handle.getDesc());
                        }
                    }
                }

                private void check(String owner, String method, String desc) {
                    if (hierarchy.containsKey(owner) && signatures.contains(method + desc)) {
                        throw new IllegalArgumentException("Potential @Saga self-invocation from " + caller + "." + name
                                + " to " + method + ". Call the Spring proxy from a separate bean.");
                    }
                }
            };
        }
    }
}
