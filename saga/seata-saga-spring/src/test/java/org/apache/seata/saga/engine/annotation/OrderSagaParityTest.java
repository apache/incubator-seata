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

import org.apache.seata.saga.engine.impl.DefaultStateMachineConfig;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.apache.seata.saga.statelang.domain.StateType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderSagaParityTest {
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Beans.class);
    private final RecordingEngine engine = context.getBean(RecordingEngine.class);
    private final Shop shop = context.getBean(Shop.class);

    @AfterEach
    void closeContext() {
        context.close();
    }

    @Test
    void sevenNodeJsonChargesOnlyPaidOrdersAndReleasesOnlyRejectedOrders() {
        assertNoStartupEffects();
        assertPaid(startJson("A"), "A", 1);
        assertRejected(startJson("B"));
        shop.balance += 100;
        assertPaid(startJson("C"), "C", 0);
    }

    @Test
    void annotatedMethodHasTheSameEffectsAndReportsRejectionToItsCaller() {
        Checkout checkout = context.getBean(Checkout.class);
        assertNoStartupEffects();
        checkout.placeOrder("A");
        assertPaid(engine.last, "A", 1);
        assertEquals(7, engine.last.getStateMachine().getStates().size());
        assertTrue(engine.last.getStateMachine().getStates().values().stream()
                .anyMatch(state -> state.getType() == StateType.CHOICE));
        SagaExecutionException rejection = assertThrows(SagaExecutionException.class, () -> checkout.placeOrder("B"));
        assertSame(engine.last, rejection.getInstance());
        assertRejected(rejection.getInstance());
        shop.balance += 100;
        checkout.placeOrder("C");
        assertPaid(engine.last, "C", 0);
    }

    @Test
    void theSameDeductionCanRequestAnotherCardWithoutReleasingStockOrCreatingAnOrder() {
        Checkout checkout = context.getBean(Checkout.class);
        assertNoStartupEffects();
        shop.balance = 50;
        checkout.offerAnotherCard("A");
        assertEquals(Arrays.asList("reserve/A", "deduct/A", "card/A"), shop.calls);
        assertEquals(1, shop.available);
        assertEquals(50, shop.balance);
        assertEquals(ExecutionStatus.SU, engine.last.getStatus());
        assertNull(engine.last.getCompensationStatus());
        StateInstance payment = engine.last.getStateList().get(1);
        assertEquals(Boolean.FALSE, payment.getOutputParams());
        assertEquals(ExecutionStatus.FA, payment.getStatus());

        shop.calls.clear();
        SagaExecutionException rejection = assertThrows(SagaExecutionException.class, () -> checkout.placeOrder("B"));
        assertRejected(rejection.getInstance());

        shop.balance += 100;
        checkout.offerAnotherCard("C");
        assertEquals(Arrays.asList("reserve/C", "deduct/C", "create/C"), shop.calls);
        assertEquals(0, shop.available);
        assertEquals(50, shop.balance);
        assertEquals(ExecutionStatus.SU, engine.last.getStatus());
        assertNull(engine.last.getCompensationStatus());
    }

    @Test
    void aBareReturnDoesNotTurnAnUnconfirmedPaymentIntoSuccess() {
        Checkout checkout = context.getBean(Checkout.class);
        shop.balance = 50;
        SagaExecutionException failure = assertThrows(SagaExecutionException.class, () -> checkout.guardOnly("A"));
        assertEquals(Arrays.asList("reserve/A", "deduct/A"), shop.calls);
        assertEquals(ExecutionStatus.UN, failure.getInstance().getStatus());
        assertNull(failure.getInstance().getCompensationStatus());
    }

    @Test
    void rollbackWithNothingToUndoMustNotReportSuccess() {
        Checkout checkout = context.getBean(Checkout.class);
        SagaExecutionException failure = assertThrows(SagaExecutionException.class, () -> checkout.cancel("A"));
        assertEquals(Collections.singletonList("card/A"), shop.calls);
        assertEquals(ExecutionStatus.FA, failure.getInstance().getStatus());
        assertNull(failure.getInstance().getCompensationStatus());
    }

    @Test
    void rollbackMarkerOutsideAnOrchestrationCannotSilentlySucceed() {
        assertThrows(IllegalStateException.class, SagaFlow::rollback);
    }

    private StateMachineInstance startJson(String id) {
        StateMachineInstance instance = engine.start("OrderSaga", null, Collections.singletonMap("orderId", id));
        assertEquals(7, instance.getStateMachine().getStates().size());
        return instance;
    }

    private void assertNoStartupEffects() {
        assertNull(engine.last);
        assertTrue(shop.calls.isEmpty());
        assertEquals(2, shop.available);
        assertEquals(150, shop.balance);
    }

    private void assertPaid(StateMachineInstance instance, String id, int remaining) {
        assertEquals(Arrays.asList("reserve/" + id, "deduct/" + id), shop.calls);
        assertEquals(remaining, shop.available);
        assertEquals(50, shop.balance);
        assertFalse(instance.isRunning());
        assertNull(instance.getException());
        assertEquals(ExecutionStatus.SU, instance.getStatus());
        assertNull(instance.getCompensationStatus());
        List<StateInstance> steps = instance.getStateList();
        assertEquals(2, steps.size());
        assertEquals(ExecutionStatus.SU, steps.get(0).getStatus());
        assertEquals(ExecutionStatus.SU, steps.get(1).getStatus());
        assertEquals(Boolean.TRUE, steps.get(1).getOutputParams());
        shop.calls.clear();
    }

    private void assertRejected(StateMachineInstance instance) {
        assertEquals(Arrays.asList("reserve/B", "deduct/B", "release/B"), shop.calls);
        assertEquals(1, shop.available);
        assertEquals(50, shop.balance);
        assertFalse(instance.isRunning());
        assertNull(instance.getException());
        assertEquals(ExecutionStatus.UN, instance.getStatus());
        assertEquals(ExecutionStatus.SU, instance.getCompensationStatus());
        List<StateInstance> steps = instance.getStateList();
        assertEquals(3, steps.size());
        assertEquals(ExecutionStatus.SU, steps.get(0).getStatus());
        assertEquals(ExecutionStatus.FA, steps.get(1).getStatus());
        assertEquals(Boolean.FALSE, steps.get(1).getOutputParams());
        assertEquals(ExecutionStatus.SU, steps.get(2).getStatus());
        assertTrue(steps.get(2).isForCompensation());
        assertEquals(steps.get(0).getId(), steps.get(2).getStateIdCompensatedFor());
        shop.calls.clear();
    }

    public static class Checkout {
        private final InventoryService inventoryService;
        private final AccountService accountService;
        private final OrderService orders;

        public Checkout(InventoryService inventoryService, AccountService accountService, OrderService orders) {
            this.orders = orders;
            this.inventoryService = inventoryService;
            this.accountService = accountService;
        }

        @Saga(name = "OrderSaga", version = "1")
        public void placeOrder(String orderId) {
            inventoryService.reserve(orderId);
            if (!accountService.deduct(orderId)) {
                SagaFlow.rollback();
            }
        }

        @Saga(name = "GuardOnly", version = "1")
        public void guardOnly(String id) {
            inventoryService.reserve(id);
            if (!accountService.deduct(id)) {
                return;
            }
            orders.create(id);
        }

        @Saga(name = "Cancel", version = "1")
        public void cancel(String id) {
            orders.requestAnotherCard(id);
            SagaFlow.rollback();
        }

        @Saga(name = "OfferAnotherCard", version = "1")
        public void offerAnotherCard(String orderId) {
            inventoryService.reserve(orderId);
            if (!accountService.deduct(orderId)) {
                orders.requestAnotherCard(orderId);
                return;
            }
            orders.create(orderId);
        }
    }

    public static class OrderService {
        private final Shop shop;

        OrderService(Shop shop) {
            this.shop = shop;
        }

        @SagaStep
        public void requestAnotherCard(String orderId) {
            shop.calls.add("card/" + orderId);
        }

        @SagaStep
        public void create(String orderId) {
            shop.calls.add("create/" + orderId);
        }
    }

    static class Shop {
        final List<String> calls = new ArrayList<>();
        int available = 2;
        int balance = 150;
    }

    public static class InventoryService {
        private final Shop shop;

        InventoryService(Shop shop) {
            this.shop = shop;
        }

        @SagaStep(compensate = "release")
        public void reserve(String orderId) {
            shop.calls.add("reserve/" + orderId);
            shop.available--;
        }

        public void release(String orderId) {
            shop.calls.add("release/" + orderId);
            shop.available++;
        }
    }

    public static class AccountService {
        private final Shop shop;

        AccountService(Shop shop) {
            this.shop = shop;
        }

        @SagaStep
        public boolean deduct(String orderId) {
            shop.calls.add("deduct/" + orderId);
            if (shop.balance < 100) {
                return false;
            }
            shop.balance -= 100;
            return true;
        }
    }

    // Even a successful void entry point must have executed the state machine.
    static class RecordingEngine extends ProcessCtrlStateMachineEngine {
        private StateMachineInstance last;

        @Override
        public StateMachineInstance start(String name, String tenant, Map<String, Object> params) {
            last = super.start(name, tenant, params);
            return last;
        }

        @Override
        public StateMachineInstance startWithBusinessKey(
                String name, String tenant, String key, Map<String, Object> params) {
            last = super.startWithBusinessKey(name, tenant, key, params);
            return last;
        }
    }

    @Configuration
    @EnableSagaOrchestration
    @Import({Shop.class, Checkout.class, OrderService.class})
    static class Beans {
        @Bean
        DefaultStateMachineConfig config() {
            DefaultStateMachineConfig config = new DefaultStateMachineConfig();
            config.setResources(new String[] {"classpath:annotation/order_saga.json"});
            config.setEnableAsync(false);
            return config;
        }

        @Bean
        RecordingEngine engine(DefaultStateMachineConfig config) {
            RecordingEngine engine = new RecordingEngine();
            engine.setStateMachineConfig(config);
            return engine;
        }

        @Bean
        InventoryService inventoryService(Shop shop) {
            return new InventoryService(shop);
        }

        @Bean
        AccountService accountService(Shop shop) {
            return new AccountService(shop);
        }
    }
}
