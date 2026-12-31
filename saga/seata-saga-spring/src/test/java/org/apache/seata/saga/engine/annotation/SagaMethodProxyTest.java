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

import org.apache.seata.saga.engine.annotation.SagaMethodTest.Actions;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.junit.jupiter.api.Test;
import org.springframework.aop.TargetClassAware;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.Arrays;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaMethodProxyTest {
    private final Actions actions = new Actions();

    private AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(Actions.class, () -> actions);
        context.register(SagaMethodTest.Beans.class);
        return context;
    }

    @Test
    void directCallFromARegisteredBeanConstructorFailsBeforeTheFirstAction() {
        assertUnsafe(ConstructorCall.class, "<init>");
    }

    @Test
    void directCallIsRejectedBeforeAnInitializationCallbackCanRunTheOriginalBody() {
        try (AnnotationConfigApplicationContext context = context()) {
            context.registerBean(Orders.class, () -> new InternalCall(actions));
            assertUnsafe(context, "afterPropertiesSet");
        }
    }

    @Test
    void boundMethodReferenceCannotCaptureTheUnproxiedTarget() {
        assertUnsafe(MethodReference.class, "callback");
    }

    @Test
    void inheritedDefaultMethodCannotCallTheEntryThroughThis() {
        assertUnsafe(DefaultCall.class, "submit");
    }

    private void assertUnsafe(Class<?> type, String caller) {
        try (AnnotationConfigApplicationContext context = context()) {
            context.register(type);
            assertUnsafe(context, caller);
        }
    }

    private void assertUnsafe(AnnotationConfigApplicationContext context, String caller) {
        BeanCreationException error = assertThrows(BeanCreationException.class, context::refresh);
        String reason = error.getMostSpecificCause().getMessage();
        assertTrue(reason.contains("@Saga self-invocation"), reason);
        assertTrue(reason.contains("." + caller + " to placeOrder"), reason);
        assertTrue(actions.calls.isEmpty());
    }

    @Test
    void inspectingAnOrdinaryTargetClassAwareBeanDoesNotInvokeItOrCompileItsTarget() {
        try (AnnotationConfigApplicationContext context = context()) {
            context.register(TargetDescriptor.class);
            context.refresh();
            TargetDescriptor descriptor = context.getBean(TargetDescriptor.class);
            assertTrue(descriptor.initialized);
            assertEquals(0, descriptor.lookups);
            assertTrue(actions.calls.isEmpty());
        }
    }

    @Test
    void aPreexistingJdkProxyCannotSilentlyDropTheSagaAdvice() {
        try (AnnotationConfigApplicationContext context = context()) {
            context.registerBean(Orders.class, () ->
                    (Orders) new ProxyFactory(new Checkout(actions)).getProxy(Orders.class.getClassLoader()));
            BeanCreationException error = assertThrows(BeanCreationException.class, context::refresh);
            String reason = error.getMostSpecificCause().getMessage();
            assertTrue(reason.contains("already proxied"), reason);
            assertTrue(actions.calls.isEmpty());
        }
    }

    @Test
    void externalCallThroughInterfaceCompensatesAndInternalOverloadRemainsOrdinaryJava() {
        try (AnnotationConfigApplicationContext context = context()) {
            context.register(Checkout.class, Caller.class);
            context.refresh();
            assertEquals(7, context.getBean(Checkout.class).regular());
            assertTrue(actions.calls.isEmpty());
            Caller caller = context.getBean(Caller.class);
            SagaExecutionException error = assertThrows(SagaExecutionException.class, () -> caller.submit("A"));
            assertEquals(ExecutionStatus.SU, error.getInstance().getCompensationStatus());
            assertEquals(Arrays.asList("stock/A", "pay/A", "restore/A"), actions.calls);
        }
    }

    static class TargetDescriptor implements TargetClassAware, InitializingBean {
        boolean initialized;
        int lookups;

        @Override
        public void afterPropertiesSet() {
            initialized = true;
        }

        @Override
        public Class<?> getTargetClass() {
            if (!initialized) {
                throw new IllegalStateException("Target descriptor is not initialized");
            }
            lookups++;
            return Checkout.class;
        }
    }

    interface Orders {
        @Saga(name = "proxyTest", version = "1")
        void placeOrder(String id);
    }

    static class ConstructorCall implements Orders {
        private final Actions actions;

        ConstructorCall(Actions actions) {
            this.actions = actions;
            placeOrder("A");
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
        }
    }

    static class InternalCall implements Orders, InitializingBean {
        private final Actions actions;

        InternalCall(Actions actions) {
            this.actions = actions;
        }

        @Override
        public void afterPropertiesSet() {
            placeOrder("A");
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
            actions.deduct(id);
            actions.create(id);
        }
    }

    static class MethodReference implements Orders {
        private final Actions actions;

        MethodReference(Actions actions) {
            this.actions = actions;
        }

        Consumer<String> callback() {
            return this::placeOrder;
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
        }
    }

    interface DefaultCaller extends Orders {
        default void submit(String id) {
            placeOrder(id);
        }
    }

    static class DefaultCall implements DefaultCaller {
        private final Actions actions;

        DefaultCall(Actions actions) {
            this.actions = actions;
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
        }
    }

    static class Checkout implements Orders {
        private final Actions actions;

        Checkout(Actions actions) {
            this.actions = actions;
        }

        int regular() {
            return placeOrder(7);
        }

        private int placeOrder(int value) {
            return value;
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
            actions.deduct(id);
            actions.create(id);
        }
    }

    static class Caller {
        private final Orders orders;

        Caller(Orders orders) {
            this.orders = orders;
        }

        void submit(String id) {
            orders.placeOrder(id);
        }
    }
}
