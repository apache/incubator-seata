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
package org.apache.seata.saga.engine.db;

import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.annotation.EnableSagaOrchestration;
import org.apache.seata.saga.engine.annotation.Saga;
import org.apache.seata.saga.engine.annotation.SagaExecutionException;
import org.apache.seata.saga.engine.annotation.SagaFlow;
import org.apache.seata.saga.engine.annotation.SagaStep;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.engine.config.DbStateMachineConfig;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.exception.ForwardInvalidException;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.engine.serializer.impl.ExceptionSerializer;
import org.apache.seata.saga.engine.store.db.DbAndReportTcStateLogStore;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.proctrl.eventing.impl.ProcessCtrlEventPublisher;
import org.apache.seata.saga.proctrl.impl.ProcessControllerImpl;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.State;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachine;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.apache.seata.saga.statelang.domain.StateType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.net.ConnectException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnnotatedSagaRecoveryTest {

    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2)
            .addScript("classpath:saga/sql/h2_init.sql")
            .build();
    private final List<String> calls = new ArrayList<>();
    private boolean paymentConfirmed;
    private boolean cardRequestConfirmed = true;
    private boolean refundConfirmed;
    private boolean connectionRefused;

    @AfterEach
    void shutDownDatabase() {
        database.shutdown();
    }

    @Test
    void unconfirmedPaymentResumesAtDeductThenRunsThePreviouslyUnseenCreateStep() {
        String instanceId;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineInstance stopped = placeOrderExpectingIncomplete(context);
            assertEquals(ExecutionStatus.UN, stopped.getStatus());
            instanceId = stopped.getId();
        }

        paymentConfirmed = true;
        resume(instanceId, false, Arrays.asList("pay/A", "create/A"));
    }

    @Test
    void losingTheDispatchAfterPaymentWasLoggedResumesAtCreateWithoutAnotherDebit() {
        paymentConfirmed = true;
        String instanceId;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(2))) {
            StateMachineInstance stopped = placeOrderExpectingIncomplete(context);
            assertEquals(ExecutionStatus.RU, stopped.getStatus());
            instanceId = stopped.getId();
        }

        resume(instanceId, true, Collections.singletonList("create/A"));
    }

    @ParameterizedTest
    @CsvSource({"false,", "true,", "false,true", "true,false"})
    void missingOrInconsistentPaymentOutputMustNotChooseAnArm(boolean paid, String output) {
        paymentConfirmed = paid;
        String id;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(2))) {
            Checkout checkout = context.getBean(Checkout.class);
            id = assertThrows(SagaExecutionException.class, () -> checkout.orderWithDecline("A"))
                    .getInstance()
                    .getId();
        }
        calls.clear();
        assertEquals(
                1,
                new JdbcTemplate(database)
                        .update(
                                "update seata_state_inst set output_params = ? where machine_inst_id = ? and name = 'account.deductOrDecline'",
                                output,
                                id));
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            expireRunningInstance(engine, id);
            ForwardInvalidException failure =
                    assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertTrue(failure.getMessage().contains("boolean result"));
            assertTrue(calls.isEmpty());
            assertEquals(2, engine.reloadStateMachineInstance(id).getStateList().size());
        }
    }

    @ParameterizedTest(name = "allowAnotherCard={0}, paid={1}, resumed action={2}")
    @CsvSource({"false, false, restore/A", "true,  false, card/A", "false, true,  create/A", "true,  true,  create/A"})
    void resumeChoiceFromLoggedPaymentWithoutChargingAgain(
            boolean allowAnotherCard, boolean paid, String expectedCall) {
        paymentConfirmed = paid;
        ExecutionStatus paymentStatus = paid ? ExecutionStatus.SU : ExecutionStatus.FA;
        String id;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(2))) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(SagaExecutionException.class, () -> {
                        if (allowAnotherCard) {
                            checkout.orderWithAnotherCard("A");
                        } else {
                            checkout.orderWithDecline("A");
                        }
                    })
                    .getInstance();
            assertEquals(Arrays.asList("stock/A", "pay/A"), calls);
            assertEquals(ExecutionStatus.RU, stopped.getStatus());
            assertNull(stopped.getCompensationStatus());
            assertEquals(paymentStatus, stopped.getStateList().get(1).getStatus());
            id = stopped.getId();
        }
        calls.clear();
        // The service would now give the opposite answer. Only the persisted result is relevant.
        paymentConfirmed = !paid;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.RU, saved.getStatus());
            assertEquals(2, saved.getStateList().size());
            StateInstance payment = saved.getStateList().get(1);
            assertEquals(paid, payment.getOutputParams());
            assertEquals(paymentStatus, payment.getStatus());
            StateMachine definition = saved.getStateMachine();
            State choice =
                    definition.getState(definition.getState(payment.getName()).getNext());
            assertNotNull(choice);
            assertEquals(StateType.CHOICE, choice.getType());
            expireRunningInstance(engine, id);

            StateMachineInstance resumed = engine.forward(id, null);
            assertEquals(Collections.singletonList(expectedCall), calls);
            assertFalse(resumed.isRunning());
            assertEquals(paymentStatus, resumed.getStateList().get(1).getStatus());
            assertEquals(3, resumed.getStateList().size());
            StateInstance branch = resumed.getStateList().get(2);
            assertEquals(ExecutionStatus.SU, branch.getStatus());
            if (!paid && !allowAnotherCard) {
                assertEquals(ExecutionStatus.UN, resumed.getStatus());
                assertEquals(ExecutionStatus.SU, resumed.getCompensationStatus());
                assertTrue(branch.isForCompensation());
                assertEquals(saved.getStateList().get(0).getId(), branch.getStateIdCompensatedFor());
            } else {
                assertEquals(ExecutionStatus.SU, resumed.getStatus());
                assertNull(resumed.getCompensationStatus());
                assertFalse(branch.isForCompensation());
            }

            StateMachineInstance finished = engine.forward(id, null);
            assertEquals(resumed.getStatus(), finished.getStatus());
            assertEquals(resumed.getCompensationStatus(), finished.getCompensationStatus());
            assertEquals(paid, finished.getStateList().get(1).getOutputParams());
            assertEquals(paymentStatus, finished.getStateList().get(1).getStatus());
            assertEquals(Collections.singletonList(expectedCall), calls);
        }
    }

    @Test
    void losingTheFinalDispatchAfterOfferingAnotherCardDoesNotReofferOrCreateAnOrder() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(3))) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(
                            SagaExecutionException.class, () -> checkout.orderWithAnotherCard("A"))
                    .getInstance();
            assertEquals(Arrays.asList("stock/A", "pay/A", "card/A"), calls);
            assertEquals(ExecutionStatus.RU, stopped.getStatus());
            id = stopped.getId();
        }
        calls.clear();
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(3, saved.getStateList().size());
            assertEquals(ExecutionStatus.FA, saved.getStateList().get(1).getStatus());
            assertEquals(Boolean.FALSE, saved.getStateList().get(1).getOutputParams());
            assertEquals(ExecutionStatus.SU, saved.getStateList().get(2).getStatus());
            expireRunningInstance(engine, id);
            StateMachineInstance resumed = engine.forward(id, null);
            assertEquals(ExecutionStatus.SU, resumed.getStatus());
            assertNull(resumed.getCompensationStatus());
            assertFalse(resumed.isRunning());
            assertEquals(3, resumed.getStateList().size());
            assertTrue(calls.isEmpty());
        }
    }

    @Test
    void unconfirmedCardRequestCannotMakeADeclinedPaymentLookSuccessful() {
        cardRequestConfirmed = false;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(
                            SagaExecutionException.class, () -> checkout.orderWithAnotherCard("A"))
                    .getInstance();
            assertEquals(Arrays.asList("stock/A", "pay/A", "card/A"), calls);
            assertEquals(ExecutionStatus.FA, stopped.getStateList().get(1).getStatus());
            assertEquals(ExecutionStatus.UN, stopped.getStateList().get(2).getStatus());
            assertEquals(ExecutionStatus.UN, stopped.getStatus());
            assertNull(stopped.getCompensationStatus());
        }
    }

    @Test
    void unconfirmedPaymentRequiresReplayPermissionEvenAfterRestart() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(SagaExecutionException.class, () -> checkout.unconfirmed("A"))
                    .getInstance();
            assertEquals(ExecutionStatus.UN, stopped.getStateList().get(1).getStatus());
            id = stopped.getId();
        }
        paymentConfirmed = true;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertThrows(ForwardInvalidException.class, () -> engine.skipAndForward(id, null));
            assertEquals(Arrays.asList("stock/A", "pay/A"), calls);
            assertNull(engine.reloadStateMachineInstance(id).getCompensationStatus());
        }
    }

    @Test
    void interruptedExceptionRouteMustNotRepeatTheRejectedAction() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(2))) {
            StateMachineInstance stopped = orderWithRollback(context).execute("A");
            id = stopped.getId();
            assertEquals(ExecutionStatus.FA, stopped.getStateList().get(1).getStatus());
            assertEquals(Arrays.asList("stock/A", "pay/A"), calls);
        }
        calls.clear();
        paymentConfirmed = true;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            orderWithRollback(context);
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            expireRunningInstance(engine, id);
            StateMachineInstance resumed = engine.forward(id, null);
            assertEquals(Collections.singletonList("restore/A"), calls);
            assertEquals(ExecutionStatus.SU, resumed.getCompensationStatus());
        }
    }

    @Test
    void anOldExceptionSummaryCannotProveWhichRouteWasSelected() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DropDispatchAfterSteps(2))) {
            id = orderWithRollback(context).execute("A").getId();
        }
        calls.clear();
        // Previous Java definitions persisted just an Exception summary, with no route decision.
        byte[] summary =
                new ExceptionSerializer().serialize(new Exception("java.lang.IllegalArgumentException: declined"));
        assertEquals(
                1,
                new JdbcTemplate(database)
                        .update(
                                "update seata_state_inst set excep = ? where machine_inst_id = ? and name = 'pay'",
                                summary,
                                id));
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            orderWithRollback(context);
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            expireRunningInstance(engine, id);
            ForwardInvalidException error = assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertTrue(error.getMessage().contains("Missing exception decision"));
            assertTrue(calls.isEmpty());
        }
    }

    @Test
    void connectionFailureWithTheSameFailedStatusDoesNotSelectRollback() {
        connectionRefused = true;
        String id;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineInstance stopped = orderWithRollback(context).execute("A");
            assertEquals(ExecutionStatus.FA, stopped.getStateList().get(1).getStatus());
            assertNull(stopped.getCompensationStatus());
            id = stopped.getId();
        }
        connectionRefused = false;
        paymentConfirmed = true;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            orderWithRollback(context);
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance result = engine.forward(id, null);
            assertEquals(ExecutionStatus.SU, result.getStatus());
            assertNull(result.getCompensationStatus());
            assertEquals(Arrays.asList("stock/A", "pay/A", "pay/A", "create/A"), calls);
        }
    }

    @Test
    void recoveryMustNotSubstituteAnotherOrderForTheOriginalRequest() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            id = placeOrderExpectingIncomplete(context).getId();
        }
        calls.clear();
        paymentConfirmed = true;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            Map<String, Object> changed = Collections.singletonMap("sagaRequest", "\"B\"");
            EngineExecutionException forward =
                    assertThrows(EngineExecutionException.class, () -> engine.forward(id, changed));
            EngineExecutionException undo =
                    assertThrows(EngineExecutionException.class, () -> engine.compensate(id, changed));
            assertTrue(forward.getMessage().contains("original Java Saga request"));
            assertTrue(undo.getMessage().contains("original Java Saga request"));
            assertTrue(calls.isEmpty());
            assertEquals(ExecutionStatus.SU, engine.forward(id, null).getStatus());
            assertEquals(Arrays.asList("pay/A", "create/A"), calls);
        }
    }

    private org.apache.seata.saga.engine.builder.Saga<String> orderWithRollback(
            AnnotationConfigApplicationContext context) {
        return new SagaFactory(context.getBean(StateMachineEngine.class))
                .create("RollbackOn", String.class)
                .version("1")
                .step("stock")
                .actionVoid(order -> calls.add("stock/" + order))
                .compensateVoid(order -> calls.add("restore/" + order))
                .step("pay")
                .actionVoid(order -> {
                    calls.add("pay/" + order);
                    if (connectionRefused) {
                        throw new ConnectException("connection refused");
                    }
                    if (!paymentConfirmed) {
                        throw new IllegalArgumentException("declined");
                    }
                })
                .rollbackOn(IllegalArgumentException.class)
                .step("create")
                .actionVoid(order -> calls.add("create/" + order))
                .build();
    }

    @Test
    void partialRefundMustNeverResumeOrderCreation() {
        String id;
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(
                            SagaExecutionException.class, () -> checkout.refundOnDecline("A"))
                    .getInstance();
            id = stopped.getId();
            assertEquals(Arrays.asList("pay/A", "create/A", "refund/A"), calls);
            assertEquals(ExecutionStatus.UN, stopped.getCompensationStatus());
        }
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertThrows(ForwardInvalidException.class, () -> engine.skipAndForward(id, null));
            refundConfirmed = true;
            StateMachineInstance compensated = engine.compensate(id, null);
            assertEquals(ExecutionStatus.SU, compensated.getCompensationStatus());
            assertEquals(Arrays.asList("pay/A", "create/A", "refund/A", "refund/A"), calls);
            engine.forward(id, null);
            assertEquals(4, calls.size());
        }
    }

    @Test
    void aStaleSuccessOnTheMachineCannotHideAnUnfinishedRefund() {
        String id;
        DbAndReportTcStateLogStore loseFinalUpdate = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateMachineFinished(StateMachineInstance instance, ProcessContext context) {
                if (instance.getCompensationStatus() == null) {
                    super.recordStateMachineFinished(instance, context);
                }
            }
        };
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig(), loseFinalUpdate)) {
            context.getBean(Checkout.class).payOnly("A");
            id = new JdbcTemplate(database).queryForObject("select id from seata_state_machine_inst", String.class);
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance refund = engine.compensate(id, null);
            assertEquals(ExecutionStatus.UN, refund.getCompensationStatus());
        }
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.SU, saved.getStatus());
            assertNull(saved.getCompensationStatus());
            assertEquals(ExecutionStatus.UN, saved.getStateList().get(0).getCompensationStatus());
            assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertEquals(Arrays.asList("pay/A", "refund/A"), calls);
        }
    }

    private void expireRunningInstance(StateMachineEngine engine, String id) {
        // The previous worker could still be running. Verify the guard, then advance only the age
        // of the machine in the test database. Keep every step, status and output intact.
        EngineExecutionException denied = assertThrows(EngineExecutionException.class, () -> engine.forward(id, null));
        assertTrue(denied.getMessage().contains("is running"), denied.getMessage());
        assertTrue(calls.isEmpty());
        long timeout = engine.getStateMachineConfig().getTransOperationTimeout();
        assertEquals(
                1,
                new JdbcTemplate(database)
                        .update(
                                "update seata_state_machine_inst set gmt_updated = ? where id = ?",
                                new Timestamp(System.currentTimeMillis() - timeout - 1000),
                                id));
    }

    private StateMachineInstance placeOrderExpectingIncomplete(AnnotationConfigApplicationContext context) {
        Checkout checkout = context.getBean(Checkout.class);
        assertTrue(calls.isEmpty());
        StateMachineInstance stopped = assertThrows(SagaExecutionException.class, () -> checkout.placeOrder("A"))
                .getInstance();
        assertNotNull(stopped.getId());
        assertEquals(Arrays.asList("stock/A", "pay/A"), calls);
        assertNull(stopped.getCompensationStatus());
        return stopped;
    }

    private void resume(String instanceId, boolean loggedPayment, List<String> expectedCalls) {
        calls.clear();
        try (AnnotationConfigApplicationContext context = start(new DbStateMachineConfig())) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(instanceId);
            assertEquals(2, saved.getStateList().size());
            assertEquals(ExecutionStatus.SU, saved.getStateList().get(0).getStatus());
            StateInstance payment = saved.getStateList().get(1);
            assertEquals(loggedPayment, payment.getOutputParams());
            assertEquals(loggedPayment ? ExecutionStatus.SU : ExecutionStatus.UN, payment.getStatus());

            // The two persisted steps cannot tell us what service to call next. The new context must
            // have reconstructed this link before either the checkout or the create method runs.
            StateMachine definition = saved.getStateMachine();
            State create =
                    definition.getState(definition.getState(payment.getName()).getNext());
            assertNotNull(create);
            assertEquals(StateType.SERVICE_TASK, create.getType());
            assertTrue(saved.getStateList().stream()
                    .noneMatch(step -> step.getName().equals(create.getName())));
            assertTrue(calls.isEmpty());

            if (loggedPayment) {
                expireRunningInstance(engine, instanceId);
            }
            StateMachineInstance resumed = engine.forward(instanceId, null);
            assertEquals(instanceId, resumed.getId());
            assertEquals(ExecutionStatus.SU, resumed.getStatus());
            assertNull(resumed.getCompensationStatus());
            assertEquals(expectedCalls, calls);
            assertTrue(resumed.getStateList().stream()
                    .anyMatch(
                            step -> step.getName().equals(create.getName()) && step.getStatus() == ExecutionStatus.SU));
        }
    }

    private AnnotationConfigApplicationContext start(DbStateMachineConfig config) {
        return start(config, new DbAndReportTcStateLogStore());
    }

    private AnnotationConfigApplicationContext start(DbStateMachineConfig config, DbAndReportTcStateLogStore logs) {
        config.setDataSource(database);
        config.setResources(new String[0]);
        config.setEnableAsync(false);
        logs.setDataSource(database);
        logs.setDbType("H2");
        logs.setTablePrefix(config.getTablePrefix());
        logs.setDefaultTenantId(config.getDefaultTenantId());
        logs.setSeqGenerator(config.getSeqGenerator());
        config.setStateLogStore(logs);

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(DbStateMachineConfig.class, () -> config);
        context.registerBean(Inventory.class, Inventory::new);
        context.registerBean(Account.class, Account::new);
        context.registerBean(Cards.class, Cards::new);
        context.registerBean(Orders.class, Orders::new);
        context.register(Beans.class);
        context.refresh();
        return context;
    }

    // Simulate losing the next event between two tasks, after the real step log was stored.
    static class DropDispatchAfterSteps extends DbStateMachineConfig {
        private final int loggedSteps;

        DropDispatchAfterSteps(int loggedSteps) {
            this.loggedSteps = loggedSteps;
        }

        @Override
        public ProcessControllerImpl createProcessorController(ProcessCtrlEventPublisher publisher) throws Exception {
            return super.createProcessorController(new ProcessCtrlEventPublisher() {
                @Override
                public boolean publish(ProcessContext event) {
                    StateMachineInstance instance =
                            (StateMachineInstance) event.getVariable(DomainConstants.VAR_NAME_STATEMACHINE_INST);
                    if (instance.getStateList().size() == loggedSteps) {
                        return false;
                    }
                    return publisher.publish(event);
                }
            });
        }
    }

    @Configuration
    @EnableSagaOrchestration
    @Import(Checkout.class)
    static class Beans {
        @Bean
        ProcessCtrlStateMachineEngine engine(DbStateMachineConfig config) {
            ProcessCtrlStateMachineEngine engine = new ProcessCtrlStateMachineEngine();
            engine.setStateMachineConfig(config);
            return engine;
        }
    }

    public static class Checkout {
        private final Inventory inventory;
        private final Account account;
        private final Cards cards;
        private final Orders orders;

        public Checkout(Inventory inventory, Account account, Cards cards, Orders orders) {
            this.inventory = inventory;
            this.account = account;
            this.cards = cards;
            this.orders = orders;
        }

        @Saga(name = "OrderSaga", version = "1")
        public void placeOrder(String orderId) {
            inventory.reserve(orderId);
            account.deduct(orderId);
            orders.create(orderId);
        }

        @Saga(name = "OrderSaga", version = "3")
        public void unconfirmed(String orderId) {
            inventory.reserve(orderId);
            account.unconfirmed(orderId);
            orders.create(orderId);
        }

        @Saga(name = "OrderSaga", version = "5")
        public void payOnly(String orderId) {
            account.pay(orderId);
        }

        @Saga(name = "OrderSaga", version = "4")
        public void refundOnDecline(String orderId) {
            account.pay(orderId);
            if (!orders.reject(orderId)) {
                SagaFlow.rollback();
            }
        }

        @Saga(name = "OrderSaga", version = "2")
        public void orderWithDecline(String orderId) {
            inventory.reserve(orderId);
            if (!account.deductOrDecline(orderId)) {
                SagaFlow.rollback();
                return;
            }
            orders.create(orderId);
        }

        @Saga(name = "AnotherCardSaga", version = "1")
        public void orderWithAnotherCard(String orderId) {
            inventory.reserve(orderId);
            if (!account.deductOrDecline(orderId)) {
                cards.requestAnotherCard(orderId);
                return;
            }
            orders.create(orderId);
        }
    }

    public class Inventory {
        @SagaStep(compensate = "release")
        public void reserve(String orderId) {
            calls.add("stock/" + orderId);
        }

        public void release(String orderId) {
            calls.add("restore/" + orderId);
        }
    }

    public class Account {
        @SagaStep
        public boolean unconfirmed(String orderId) {
            return deduct(orderId);
        }

        @SagaStep(compensate = "refund")
        public void pay(String orderId) {
            calls.add("pay/" + orderId);
        }

        public boolean refund(String orderId) {
            calls.add("refund/" + orderId);
            return refundConfirmed;
        }

        @SagaStep(idempotent = true)
        public boolean deduct(String orderId) {
            calls.add("pay/" + orderId);
            return paymentConfirmed;
        }

        @SagaStep
        public boolean deductOrDecline(String orderId) {
            return deduct(orderId);
        }
    }

    public class Cards {
        @SagaStep
        public boolean requestAnotherCard(String orderId) {
            calls.add("card/" + orderId);
            return cardRequestConfirmed;
        }
    }

    public class Orders {
        @SagaStep
        public boolean reject(String orderId) {
            create(orderId);
            return false;
        }

        @SagaStep
        public void create(String orderId) {
            calls.add("create/" + orderId);
        }
    }
}
