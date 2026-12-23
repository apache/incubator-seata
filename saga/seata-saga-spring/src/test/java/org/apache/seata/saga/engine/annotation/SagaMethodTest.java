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
import org.apache.seata.saga.engine.impl.DefaultStateMachineConfig;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Async;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaMethodTest {
    private final Actions actions = new Actions();

    private AnnotationConfigApplicationContext start(Class<?> checkout) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(Actions.class, () -> actions);
        context.register(Beans.class, checkout);
        try {
            context.refresh();
            return context;
        } catch (RuntimeException ex) {
            context.close();
            throw ex;
        }
    }

    @Test
    void rejectionStopsBeforeTheFollowingStepEvenWhenTheJavaCallerIgnoresTheBoolean() {
        try (AnnotationConfigApplicationContext context = start(Checkout.class)) {
            Orders orders = context.getBean(Orders.class);
            assertTrue(actions.calls.isEmpty());
            assertEquals("regular", orders.placeOrder(12));
            StateMachineInstance failed = assertThrows(SagaExecutionException.class, () -> orders.placeOrder("A"))
                    .getInstance();
            assertEquals(Arrays.asList("stock/A", "pay/A", "restore/A"), actions.calls);
            assertEquals(ExecutionStatus.SU, failed.getCompensationStatus());
            assertEquals(Boolean.FALSE, failed.getStateList().get(1).getOutputParams());
            actions.calls.clear();
            actions.paid = true;
            orders.placeOrder("B");
            assertEquals(Arrays.asList("stock/B", "pay/B", "create/B"), actions.calls);
        }
    }

    @Test
    void nullDoesNotMeanConfirmedRejectionAndAFailedReleaseDoesNotCountAsSuccess() {
        try (AnnotationConfigApplicationContext context = start(Checkout.class)) {
            Orders orders = context.getBean(Orders.class);
            actions.paid = null;
            StateMachineInstance unknown = assertThrows(SagaExecutionException.class, () -> orders.placeOrder("A"))
                    .getInstance();
            assertEquals(Arrays.asList("stock/A", "pay/A"), actions.calls);
            assertEquals(ExecutionStatus.UN, unknown.getStatus());
            assertNull(unknown.getCompensationStatus());

            actions.calls.clear();
            actions.paid = false;
            actions.released = false;
            StateMachineInstance rejected = assertThrows(SagaExecutionException.class, () -> orders.placeOrder("B"))
                    .getInstance();
            assertEquals(Arrays.asList("stock/B", "pay/B", "restore/B"), actions.calls);
            assertEquals(ExecutionStatus.UN, rejected.getCompensationStatus());
            assertEquals(Boolean.FALSE, rejected.getStateList().get(2).getOutputParams());
        }
    }

    @Test
    void aBooleanGuardMayOnlySkipTheRemainingStepsWhenFalse() {
        try (AnnotationConfigApplicationContext context = start(Guarded.class)) {
            Guarded guarded = context.getBean(Guarded.class);
            assertTrue(actions.calls.isEmpty());
            assertThrows(SagaExecutionException.class, () -> guarded.earlyReturn("A"));
            assertThrows(SagaExecutionException.class, () -> guarded.positiveGuard("B"));
            assertEquals(
                    Arrays.asList("stock/A", "pay/A", "restore/A", "stock/B", "pay/B", "restore/B"), actions.calls);
            actions.calls.clear();
            actions.paid = true;
            guarded.earlyReturn("C");
            guarded.positiveGuard("D");
            assertEquals(Arrays.asList("stock/C", "pay/C", "create/C", "stock/D", "pay/D", "create/D"), actions.calls);
        }
    }

    @Test
    void guardsMustNotHideBusinessLogicOrContradictTheStepContract() {
        assertInvalid(FallThrough.class, "onFalse");
        assertInvalid(Contradiction.class, "onFalse");
        assertInvalid(ConflictingAlternative.class, "onFalse");
        assertInvalid(Loop.class, "Unsupported @Saga");
    }

    @Test
    void boxedGuardStopsOnNullBeforeEitherBranchAndStillHonorsTheExplicitFalsePolicy() {
        try (AnnotationConfigApplicationContext context = start(Conditional.class)) {
            Conditional checkout = context.getBean(Conditional.class);
            actions.paid = null;
            StateMachineInstance unknown = assertThrows(SagaExecutionException.class, () -> checkout.run("A"))
                    .getInstance();
            assertEquals(ExecutionStatus.UN, unknown.getStatus());
            assertNull(unknown.getCompensationStatus());
            assertEquals(Arrays.asList("stock/A", "pay/A"), actions.calls);
            actions.calls.clear();
            actions.paid = false;
            assertThrows(SagaExecutionException.class, () -> checkout.run("B"));
            assertEquals(Arrays.asList("stock/B", "pay/B", "restore/B"), actions.calls);
            actions.calls.clear();
            actions.paid = true;
            checkout.run("C");
            assertEquals(Arrays.asList("stock/C", "pay/C", "create/C"), actions.calls);
        }
    }

    @Test
    void requireADurableWaitAndAnUnambiguousRefundBeforeExecutingAnything() {
        assertInvalid(NonDurableWait.class, "durable");
        assertInvalid(NonDurableKey.class, "requestAsBusinessKey");
        assertInvalid(AmbiguousRefund.class, "PaymentResult");
        assertThrows(IllegalStateException.class, SagaFlow::awaitPayment);
        assertThrows(IllegalStateException.class, PaymentResult.UNKNOWN::isPaid);
    }

    @Test
    void anAuditAfterAConditionalCreateCannotAcknowledgeADeclinedPayment() {
        assertInvalid(ConditionalOrder.class, "declined payment");
    }

    @Test
    void unsupportedCodeFailsDuringStartupWithoutTrialInvocations() {
        assertInvalid(ChangedRequest.class, "Unsupported @Saga");
        assertInvalid(MissingStep.class, "Missing @SagaStep");
        assertInvalid(MissingCompensation.class, "Cannot bind");
        assertInvalid(DeferredCompensation.class, "@Async");
        assertInvalid(FinalEntry.class, "proxyable");
    }

    private void assertInvalid(Class<?> type, String reason) {
        BeanCreationException error = assertThrows(BeanCreationException.class, () -> start(type));
        assertTrue(error.getMessage().contains(reason), error.getMessage());
        assertTrue(actions.calls.isEmpty());
    }

    @Configuration
    @EnableSagaOrchestration
    static class Beans {
        @Bean
        DefaultStateMachineConfig config() {
            DefaultStateMachineConfig config = new DefaultStateMachineConfig();
            config.setResources(new String[0]);
            config.setEnableAsync(false);
            return config;
        }

        @Bean
        ProcessCtrlStateMachineEngine engine(DefaultStateMachineConfig config) {
            ProcessCtrlStateMachineEngine engine = new ProcessCtrlStateMachineEngine();
            engine.setStateMachineConfig(config);
            return engine;
        }
    }

    interface Orders {
        @Saga(name = "checkout", version = "1")
        void placeOrder(String id);

        String placeOrder(int id);
    }

    interface Payment {
        @SagaStep(onFalse = Outcome.REJECTED_AND_COMPENSATE)
        Boolean deduct(String id);
    }

    static class Actions implements Payment {
        final List<String> calls = new ArrayList<>();
        Boolean paid = false;
        boolean released = true;

        @SagaStep(compensate = "release")
        public void reserve(String id) {
            calls.add("stock/" + id);
        }

        public boolean release(String id) {
            calls.add("restore/" + id);
            return released;
        }

        @Override
        public Boolean deduct(String id) {
            calls.add("pay/" + id);
            return paid;
        }

        @SagaStep(onFalse = Outcome.REJECTED_AND_COMPENSATE)
        public boolean pay(String id) {
            return deduct(id);
        }

        @SagaStep(compensate = "release")
        public boolean update(String id) {
            return deduct(id);
        }

        @SagaStep
        public PaymentResult charge(String id) {
            calls.add("charge/" + id);
            return PaymentResult.DECLINED;
        }

        @SagaStep
        public void audit(String id) {
            calls.add("audit/" + id);
        }

        @SagaStep(onFalse = Outcome.SUCCEEDED)
        public boolean optional(String id) {
            return deduct(id);
        }

        @SagaStep
        public void create(String id) {
            calls.add("create/" + id);
        }

        @SagaStep(compensate = "missing")
        public void invalid(String id) {
            calls.add("invalid/" + id);
        }

        @SagaStep(compensate = "asyncRelease")
        public void deferred(String id) {
            calls.add("deferred/" + id);
        }

        @Async
        public void asyncRelease(String id) {
            calls.add("async/" + id);
        }
    }

    static class Checkout implements Orders {
        private final Actions actions;
        private final Payment payment;

        Checkout(Actions actions) {
            this.actions = actions;
            this.payment = actions;
        }

        @Override
        public void placeOrder(String id) {
            actions.reserve(id);
            payment.deduct(id);
            actions.create(id);
        }

        @Override
        public String placeOrder(int id) {
            return "regular";
        }
    }

    static class Guarded {
        final Actions actions;

        Guarded(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "guard", version = "1")
        public void earlyReturn(String id) {
            actions.reserve(id);
            if (!actions.pay(id)) {
                return;
            }
            actions.create(id);
        }

        @Saga(name = "guard", version = "2")
        public void positiveGuard(String id) {
            actions.reserve(id);
            if (actions.pay(id)) {
                actions.create(id);
            }
        }
    }

    static class FallThrough {
        final Actions actions;

        FallThrough(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "fallThrough", version = "1")
        public void run(String id) {
            if (actions.pay(id)) {
                actions.reserve(id);
            }
            actions.create(id);
        }
    }

    static class ConflictingAlternative {
        final Actions actions;

        ConflictingAlternative(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "conflict", version = "1")
        public void run(String id) {
            if (!actions.pay(id)) {
                actions.reserve(id);
                return;
            }
            actions.create(id);
        }
    }

    static class Contradiction {
        final Actions actions;

        Contradiction(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "contradiction", version = "1")
        public void run(String id) {
            if (actions.optional(id)) {
                actions.create(id);
            }
        }
    }

    static class Loop {
        final Actions actions;

        Loop(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "loop", version = "1")
        public void run(String id) {
            while (actions.pay(id)) {
                actions.create(id);
            }
        }
    }

    static class Conditional {
        final Actions actions;

        Conditional(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "conditional", version = "1")
        public void run(String id) {
            actions.reserve(id);
            if (actions.deduct(id)) {
                actions.create(id);
            }
        }
    }

    static class NonDurableKey {
        final Actions actions;

        NonDurableKey(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "nonDurableKey", version = "1", requestAsBusinessKey = true)
        public void run(String id) {
            actions.create(id);
        }
    }

    static class ConditionalOrder {
        final Actions actions;

        ConditionalOrder(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "conditionalOrder", version = "1")
        public void run(String id) {
            if (actions.charge(id).isPaid()) {
                actions.create(id);
            }
            actions.audit(id);
        }
    }

    static class NonDurableWait {
        @Saga(name = "wait", version = "1")
        public void run(String id) {
            SagaFlow.awaitPayment();
        }
    }

    static class AmbiguousRefund {
        final Actions actions;

        AmbiguousRefund(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "ambiguous", version = "1")
        public void run(String id) {
            if (!actions.update(id)) {
                SagaFlow.awaitPayment();
            }
            actions.create(id);
        }
    }

    static class ChangedRequest {
        final Actions actions;

        ChangedRequest(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "changed", version = "1")
        public void run(String id) {
            actions.reserve(id.trim());
        }
    }

    static class MissingStep {
        final Actions actions;

        MissingStep(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "unmarked", version = "1")
        public void run(String id) {
            actions.release(id);
        }
    }

    static class MissingCompensation {
        final Actions actions;

        MissingCompensation(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "missing", version = "1")
        public void run(String id) {
            actions.invalid(id);
        }
    }

    static class DeferredCompensation {
        final Actions actions;

        DeferredCompensation(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "deferred", version = "1")
        public void run(String id) {
            actions.deferred(id);
        }
    }

    static class FinalEntry {
        final Actions actions;

        FinalEntry(Actions actions) {
            this.actions = actions;
        }

        @Saga(name = "final", version = "1")
        public final void run(String id) {
            actions.reserve(id);
        }
    }
}
