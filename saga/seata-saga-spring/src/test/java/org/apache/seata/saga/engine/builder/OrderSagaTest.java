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
package org.apache.seata.saga.engine.builder;

import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.impl.DefaultStateMachineConfig;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderSagaTest {

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Beans.class);
    private final OrderActions actions = context.getBean(OrderActions.class);
    private final Checkout checkout = context.getBean(Checkout.class);

    @AfterEach
    void closeContext() {
        context.close();
    }

    @Test
    void buildsAtStartupAndRunsEachOrderInItsOwnInstance() {
        assertTrue(actions.calls.isEmpty());
        StateMachineInstance first = checkout.place("A");
        StateMachineInstance second = checkout.place("B");
        assertEquals(ExecutionStatus.SU, first.getStatus());
        assertEquals(ExecutionStatus.SU, second.getStatus());
        assertNull(first.getCompensationStatus());
        assertNull(second.getCompensationStatus());
        assertNotSame(first, second);
        assertEquals(Arrays.asList("stock:A", "pay:A", "create:A", "stock:B", "pay:B", "create:B"), actions.calls);
    }

    @Test
    void keepsInFlightOrderOnItsVersionWhenANewVersionIsRegistered() {
        SagaFactory factory = context.getBean(SagaFactory.class);
        List<String> payments = new ArrayList<>();
        SagaBuilder<String> upgrade = factory.create("versionedOrder", String.class)
                .version("2")
                .step("pay")
                .actionVoid(id -> payments.add("v2:" + id));
        AtomicReference<Saga<String>> versionTwo = new AtomicReference<>();
        Saga<String> versionOne = factory.create("versionedOrder", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> versionTwo.set(upgrade.build()))
                .step("pay")
                .actionVoid(id -> payments.add("v1:" + id))
                .build();

        StateMachineInstance first = versionOne.execute("A");
        assertEquals(ExecutionStatus.SU, first.getStatus());
        assertNotNull(versionTwo.get());
        StateMachineInstance second = versionTwo.get().execute("B");
        assertEquals(ExecutionStatus.SU, second.getStatus());
        assertEquals(Arrays.asList("v1:A", "v2:B"), payments);
        assertNotNull(first.getMachineId());
        assertNotNull(second.getMachineId());
        assertNotEquals(first.getMachineId(), second.getMachineId());
        assertNull(first.getStateMachine().getContent());
        assertNull(second.getStateMachine().getContent());
    }

    @Test
    void retriesPaymentAndContinues() {
        actions.timeouts = 2;
        StateMachineInstance result = checkout.place("A");
        assertEquals(ExecutionStatus.SU, result.getStatus());
        assertNull(result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "pay:A", "pay:A", "create:A"), actions.calls);
    }

    @Test
    void stopsAfterPaymentRetriesAreExhausted() {
        actions.timeouts = 3;
        StateMachineInstance result = checkout.place("A");
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "pay:A", "pay:A"), actions.calls);
    }

    @Test
    void restoresOnlyStockWhenBalanceIsInsufficient() {
        actions.insufficientBalance = true;
        StateMachineInstance result = checkout.place("A");
        assertNotEquals(ExecutionStatus.SU, result.getStatus());
        assertEquals(ExecutionStatus.SU, result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "restore:A"), actions.calls);
    }

    @Test
    void declinedPaymentCompensatesOnlyStockAndKeepsFalse() {
        actions.declined = true;
        StateMachineInstance result = checkout.place("A");
        assertEquals(Arrays.asList("stock:A", "pay:A", "restore:A"), actions.calls);
        assertEquals(ExecutionStatus.FA, result.getStateList().get(1).getStatus());
        assertEquals(Boolean.FALSE, result.getStateList().get(1).getOutputParams());
        assertNull(result.getStateList().get(1).getException());
        assertNotEquals(ExecutionStatus.SU, result.getStatus());
        assertEquals(ExecutionStatus.SU, result.getCompensationStatus());
    }

    @Test
    void anotherChannelCanLeaveTheSameFalseUnconfirmed() {
        actions.declined = true;
        Saga<Order> otherChannel = Beans.orders(context.getBean(SagaFactory.class), actions, "3", Outcome.UNKNOWN);
        StateMachineInstance result = otherChannel.execute(new Order("A"));
        assertEquals(Arrays.asList("stock:A", "pay:A"), actions.calls);
        assertEquals(ExecutionStatus.UN, result.getStateList().get(1).getStatus());
        assertEquals(Boolean.FALSE, result.getStateList().get(1).getOutputParams());
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
    }

    @Test
    void refundsBeforeRestoringStockWhenOrderIsRejected() {
        actions.rejectOrder = true;
        StateMachineInstance result = checkout.place("A");
        assertNotEquals(ExecutionStatus.SU, result.getStatus());
        assertEquals(ExecutionStatus.SU, result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "create:A", "refund:A", "restore:A"), actions.calls);
    }

    @Test
    void aFailedRefundDoesNotReportSuccessfulCompensation() {
        actions.rejectOrder = true;
        actions.refundFails = true;
        StateMachineInstance result = checkout.place("A");
        assertNotEquals(ExecutionStatus.SU, result.getStatus());
        assertEquals(ExecutionStatus.UN, result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "create:A", "refund:A"), actions.calls);
    }

    @Test
    void unconfirmedRefundStopsCompensationAndKeepsTheReturnedFalse() {
        actions.rejectOrder = true;
        actions.refundUnconfirmed = true;
        StateMachineInstance result = checkout.place("A");
        assertEquals(ExecutionStatus.UN, result.getCompensationStatus());
        assertEquals(Arrays.asList("stock:A", "pay:A", "create:A", "refund:A"), actions.calls);
        assertEquals(Boolean.FALSE, result.getStateList().get(3).getOutputParams());
    }

    static class Order {
        final String id;

        Order(String id) {
            this.id = id;
        }
    }

    static class Checkout {
        private final Saga<Order> orders;

        Checkout(Saga<Order> orders) {
            this.orders = orders;
        }

        StateMachineInstance place(String id) {
            return orders.execute(new Order(id));
        }
    }

    static class OrderActions {
        final List<String> calls = new ArrayList<>();
        int timeouts;
        boolean insufficientBalance;
        boolean declined;
        boolean rejectOrder;
        boolean refundFails;
        boolean refundUnconfirmed;

        boolean refund(Order order) {
            calls.add("refund:" + order.id);
            if (refundFails) {
                throw new IllegalStateException("refund timed out");
            }
            return !refundUnconfirmed;
        }

        boolean pay(Order order) {
            calls.add("pay:" + order.id);
            if (timeouts > 0) {
                timeouts--;
                throw new IllegalStateException("payment timed out");
            }
            if (insufficientBalance) {
                throw new IllegalArgumentException("insufficient balance");
            }
            return !declined;
        }

        void create(Order order) {
            calls.add("create:" + order.id);
            if (rejectOrder) {
                throw new IllegalArgumentException("order rejected");
            }
        }
    }

    @Configuration
    @Import({OrderActions.class, Checkout.class})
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

        @Bean
        SagaFactory sagaFactory(StateMachineEngine engine) {
            return new SagaFactory(engine);
        }

        @Bean
        Saga<Order> orderSaga(SagaFactory factory, OrderActions actions) {
            return orders(factory, actions, "2", Outcome.REJECTED_AND_COMPENSATE);
        }

        static Saga<Order> orders(SagaFactory factory, OrderActions actions, String version, Outcome onFalse) {
            return factory.create("order", Order.class)
                    .version(version)
                    .step("stock")
                    .actionVoid(order -> actions.calls.add("stock:" + order.id))
                    .compensateVoid(order -> actions.calls.add("restore:" + order.id))
                    .step("pay")
                    .actionWithOutcome(actions::pay, paid -> paid ? Outcome.SUCCEEDED : onFalse)
                    .retry(IllegalStateException.class, 2)
                    .rollbackOn(IllegalArgumentException.class)
                    .compensate(actions::refund, Boolean.TRUE::equals)
                    .step("create")
                    .actionVoid(actions::create)
                    .rollbackOn(IllegalArgumentException.class)
                    .build();
        }
    }
}
