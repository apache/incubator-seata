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

import org.apache.seata.saga.engine.builder.Outcome;
import org.apache.seata.saga.engine.builder.SagaBuilder;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.springframework.aop.support.AopUtils;
import org.springframework.asm.Type;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Async;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/** Resolve exact call targets on the injected services. No application method runs during discovery. */
final class SagaMethodCompiler {
    private SagaMethodCompiler() {}

    static <T> Function<Object, StateMachineInstance> compile(
            SagaFactory factory, Object bean, Method entry, Saga saga, Class<T> requestType) {
        if (saga.requestAsBusinessKey() && (requestType != String.class || !factory.isPersistent())) {
            throw new IllegalArgumentException(
                    "requestAsBusinessKey requires a String request and a state log: " + entry);
        }
        SagaBuilder<T> builder = factory.create(saga.name(), requestType).version(saga.version());
        List<SagaMethodReader.Call> calls = SagaMethodReader.read(entry);
        List<String> names = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        for (SagaMethodReader.Call call : calls) {
            String name = call.field + "." + call.method;
            int occurrence = counts.merge(name, 1, Integer::sum);
            names.add(occurrence == 1 ? name : name + "~" + occurrence);
        }

        // Carry the refund only along the declined arm. Never guess a refund at a merge
        // of different payment attempts. Each expanded call site has its own log identity.
        Map<Integer, Integer> declined = new HashMap<>();
        Map<Integer, Consumer<SagaBuilder<T>>> refunds = new HashMap<>();
        for (int i = 0; i < calls.size(); i++) {
            SagaMethodReader.Call call = calls.get(i);
            builder.step(names.get(i));
            String next = target(names, call.next);
            int source = declined.getOrDefault(i, NO_PAYMENT);
            if (call.iterationLimit()) {
                builder.actionWithOutcome(request -> null, result -> Outcome.UNKNOWN)
                        .allowForwardRetry(false)
                        .next(next);
                continue;
            }
            if (call.awaitPayment()) {
                if (source == AMBIGUOUS) {
                    throw new IllegalArgumentException(
                            "Use a single PaymentResult decline path before awaitPayment in " + entry);
                }
                builder.awaitPayment().next(next);
                if (refunds.containsKey(source)) {
                    refunds.get(source).accept(builder);
                }
                propagate(declined, call.next, NO_PAYMENT);
                continue;
            }
            try {
                Field field = entry.getDeclaringClass().getDeclaredField(call.field);
                ReflectionUtils.makeAccessible(field);
                Object service = field.get(bean);
                if (service == null
                        || service == bean
                        || !Type.getInternalName(field.getType()).equals(call.owner)) {
                    throw new IllegalArgumentException("Expected an injected service for " + field);
                }
                Method action = serviceMethod(field.getType(), call.method, requestType);
                if (!Type.getMethodDescriptor(action).equals(call.descriptor)) {
                    throw new IllegalArgumentException("Unexpected @SagaStep signature for " + action);
                }
                Consumer<SagaBuilder<T>> undo = bind(
                        builder,
                        service,
                        action,
                        field.getType(),
                        requestType,
                        next,
                        call.guarded ? target(names, call.whenFalse) : null,
                        call.loopTest);
                boolean payment = action.getReturnType() == PaymentResult.class;
                if (undo != null) {
                    undo.accept(builder);
                    if (payment) {
                        refunds.put(i, undo);
                    }
                }
                propagate(declined, call.next, payment ? NO_PAYMENT : source);
                if (call.guarded) {
                    // An arbitrary boolean's compensator need not be a refund.
                    int rejected = payment ? i : undo == null ? source : AMBIGUOUS;
                    propagate(declined, call.whenFalse, rejected);
                }
            } catch (ReflectiveOperationException ex) {
                throw new IllegalArgumentException(
                        "Cannot bind " + call.field + "." + call.method + " in " + entry, ex);
            }
        }
        org.apache.seata.saga.engine.builder.Saga<T> compiled = builder.build();
        if (saga.requestAsBusinessKey()) {
            return request -> {
                String key = (String) request;
                if (key == null || key.trim().isEmpty() || key.length() > 48) {
                    throw new IllegalArgumentException("Expected a non-blank business key of at most 48 characters");
                }
                return compiled.execute(key, requestType.cast(request));
            };
        }
        return request -> compiled.execute(requestType.cast(request));
    }

    private static final int NO_PAYMENT = -1;
    private static final int AMBIGUOUS = -2;

    private static void propagate(Map<Integer, Integer> declined, int target, int source) {
        if (target >= 0) {
            declined.merge(target, source, (left, right) -> left.equals(right) ? left : AMBIGUOUS);
        }
    }

    private static String target(List<String> names, int index) {
        if (index == SagaMethodReader.END) {
            return SagaBuilder.SUCCESS;
        }
        if (index == SagaMethodReader.ROLLBACK) {
            return SagaBuilder.ROLLBACK;
        }
        return names.get(index);
    }

    private static <T> Consumer<SagaBuilder<T>> bind(
            SagaBuilder<T> builder,
            Object service,
            Method action,
            Class<?> serviceType,
            Class<T> requestType,
            String next,
            String whenFalse,
            boolean loopTest)
            throws NoSuchMethodException {
        Method implementation = checkServiceMethod(service, action);
        SagaStep step = AnnotatedElementUtils.findMergedAnnotation(implementation, SagaStep.class);
        if (step == null) {
            throw new IllegalArgumentException("Missing @SagaStep on " + action);
        }
        builder.allowForwardRetry(step.idempotent());
        Outcome onFalse = step.onFalse();
        if (whenFalse != null && onFalse == Outcome.SUCCEEDED) {
            throw new IllegalArgumentException("A boolean branch conflicts with onFalse = SUCCEEDED on " + action);
        }
        // A bare early return has no explicit alternative. Preserve the original guard contract:
        // without a decision an unconfirmed payment must not silently become a successful checkout.
        boolean simpleGuard = !loopTest && SagaBuilder.SUCCESS.equals(whenFalse) && !SagaBuilder.ROLLBACK.equals(next);
        if (whenFalse != null
                && !simpleGuard
                && onFalse == Outcome.REJECTED_AND_COMPENSATE
                && !SagaBuilder.ROLLBACK.equals(whenFalse)) {
            throw new IllegalArgumentException("A boolean branch conflicts with onFalse on " + action);
        }
        if (action.getReturnType() == PaymentResult.class) {
            if (onFalse == Outcome.SUCCEEDED || step.idempotent()) {
                throw new IllegalArgumentException("Payments require confirmation before proceeding: " + action);
            }
            String decline = simpleGuard || whenFalse == null
                    ? (onFalse == Outcome.REJECTED_AND_COMPENSATE ? SagaBuilder.ROLLBACK : null)
                    : whenFalse;
            builder.payment(
                    request -> {
                        PaymentResult result = (PaymentResult) invoke(action, service, request);
                        return result == null || result == PaymentResult.UNKNOWN ? null : result.isPaid();
                    },
                    next,
                    decline);
        } else if (whenFalse != null && !simpleGuard) {
            builder.branch(request -> (Boolean) invoke(action, service, request), next, whenFalse);
        } else if (action.getReturnType() == void.class) {
            if (onFalse != Outcome.UNKNOWN) {
                throw new IllegalArgumentException("A void step cannot declare onFalse: " + action);
            }
            builder.actionVoid(request -> invoke(action, service, request)).next(next);
        } else {
            builder.actionWithOutcome(
                            request -> (Boolean) invoke(action, service, request),
                            result -> result == null ? Outcome.UNKNOWN : result ? Outcome.SUCCEEDED : onFalse)
                    .next(next);
        }
        if (!step.compensate().isEmpty()) {
            Method undo = serviceMethod(serviceType, step.compensate(), requestType);
            checkServiceMethod(service, undo);
            if (undo.equals(action)) {
                throw new IllegalArgumentException("A step cannot compensate itself: " + action);
            }
            if (undo.getReturnType() == PaymentResult.class) {
                throw new IllegalArgumentException("Expected a void or boolean compensation: " + undo);
            }
            if (undo.getReturnType() == void.class) {
                return stepBuilder -> stepBuilder.compensateVoid(request -> invoke(undo, service, request));
            }
            return stepBuilder ->
                    stepBuilder.compensate(request -> (Boolean) invoke(undo, service, request), Boolean.TRUE::equals);
        }
        return null;
    }

    private static Method checkServiceMethod(Object service, Method method) {
        Class<?> type = AopUtils.isAopProxy(service) ? AopUtils.getTargetClass(service) : service.getClass();
        Method implementation = AopUtils.getMostSpecificMethod(method, type);
        requireSynchronous(implementation, type);
        if (AopUtils.isCglibProxy(service) && Modifier.isFinal(implementation.getModifiers())) {
            throw new IllegalArgumentException("Cannot invoke a final method on a class proxy: " + implementation);
        }
        return implementation;
    }

    static void requireSynchronous(Method method, Class<?> type) {
        if (AnnotatedElementUtils.hasAnnotation(method, Async.class)
                || AnnotatedElementUtils.hasAnnotation(type, Async.class)) {
            throw new IllegalArgumentException("An @Async method cannot confirm a synchronous Saga step: " + method);
        }
    }

    private static Method serviceMethod(Class<?> serviceType, String name, Class<?> requestType)
            throws NoSuchMethodException {
        Method method = serviceType.getMethod(name, requestType);
        Class<?> result = method.getReturnType();
        if (Modifier.isStatic(method.getModifiers())
                || (result != void.class
                        && result != boolean.class
                        && result != Boolean.class
                        && result != PaymentResult.class)) {
            throw new IllegalArgumentException("Expected a void, boolean or PaymentResult service method: " + method);
        }
        ReflectionUtils.makeAccessible(method);
        return method;
    }

    private static Object invoke(Method method, Object service, Object request) throws Exception {
        try {
            return method.invoke(service, request);
        } catch (InvocationTargetException ex) {
            ReflectionUtils.rethrowException(ex.getTargetException());
            throw ex;
        }
    }
}
