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

import org.apache.seata.common.exception.StoreException;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.annotation.EnableSagaOrchestration;
import org.apache.seata.saga.engine.annotation.PaymentResult;
import org.apache.seata.saga.engine.annotation.Saga;
import org.apache.seata.saga.engine.annotation.SagaExecutionException;
import org.apache.seata.saga.engine.annotation.SagaFlow;
import org.apache.seata.saga.engine.annotation.SagaStep;
import org.apache.seata.saga.engine.config.DbStateMachineConfig;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.exception.ForwardInvalidException;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.engine.pcext.StateInstruction;
import org.apache.seata.saga.engine.store.db.DbAndReportTcStateLogStore;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.proctrl.impl.ProcessContextImpl;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnnotatedSagaPaymentTest {

    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2)
            .addScript("classpath:saga/sql/h2_init.sql")
            .build();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private PaymentResult result = PaymentResult.DECLINED;
    private boolean responseLost;

    @AfterEach
    void shutDownDatabase() {
        database.shutdown();
    }

    @Test
    void bareReturnAfterAnExplicitDeclineDoesNotAcknowledgeTheOrder() {
        try (AnnotationConfigApplicationContext context = start()) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance stopped = assertThrows(SagaExecutionException.class, () -> checkout.guard("A"))
                    .getInstance();
            assertEquals(ExecutionStatus.FA, last(stopped).getStatus());
            assertNotEquals(ExecutionStatus.SU, stopped.getStatus());
            assertNull(stopped.getCompensationStatus());
            assertEquals(Arrays.asList("reserve/A", "pay/A"), calls);
        }
    }

    @Test
    void firstCardPaidSkipsTheWaitAndRunsTheCommonTail() {
        result = PaymentResult.PAID;
        try (AnnotationConfigApplicationContext context = start()) {
            context.getBean(Checkout.class).placeOrder("A");
            assertEquals(Arrays.asList("reserve/A", "pay/A", "create/A"), calls);
            String id =
                    new JdbcTemplate(database).queryForObject("select id from seata_state_machine_inst", String.class);
            StateMachineInstance completed =
                    context.getBean(StateMachineEngine.class).reloadStateMachineInstance(id);
            assertEquals(3, completed.getStateList().size());
            assertCompleted(completed);
        }
    }

    @Test
    void recoverByBusinessKeyWhenTheCallerLostTheWaitingResponse() {
        checkout(ExecutionStatus.WA);
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            Checkout service = context.getBean(Checkout.class);
            assertThrows(IllegalArgumentException.class, () -> service.placeOrder("  "));
            assertThrows(StoreException.class, () -> service.placeOrder("A"));
            assertEquals(
                    1,
                    new JdbcTemplate(database)
                            .queryForObject("select count(*) from seata_state_machine_inst", Integer.class));
            StateMachineInstance stored = engine.getStateMachineConfig()
                    .getStateLogStore()
                    .getStateMachineInstanceByBusinessKey(
                            "A", engine.getStateMachineConfig().getDefaultTenantId());
            StateInstance secondCard = stored.getStateList().stream()
                    .filter(state -> "SagaFlow.awaitPayment".equals(state.getName()))
                    .findFirst()
                    .orElseThrow(AssertionError::new);
            assertWaiting(engine.reloadStateMachineInstance(stored.getId()), secondCard.getId());
            assertCompleted(SagaFlow.resumePayment(engine, stored.getId(), secondCard.getId(), PaymentResult.PAID));
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);
        }
    }

    @Test
    void onlyAConfirmedCallbackForTheWaitingStepCanContinueAfterRestart() {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertWaiting(engine.reloadStateMachineInstance(id), stepId);
            assertWaiting(engine.forward(id, null), stepId);
            assertWaiting(engine.skipAndForward(id, null), stepId);
            assertThrows(EngineExecutionException.class, () -> engine.compensate(id, null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SagaFlow.resumePayment(engine, id, "missing", PaymentResult.PAID));
            String cardRequestId = waiting.getStateList().get(2).getId();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SagaFlow.resumePayment(engine, id, cardRequestId, PaymentResult.PAID));
            assertWaiting(SagaFlow.resumePayment(engine, id, stepId, PaymentResult.UNKNOWN), stepId);
            assertWaiting(engine.reloadStateMachineInstance(id), stepId);
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);

            StateMachineInstance completed = SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID);
            assertEquals(id, completed.getId());
            assertCompleted(completed);
        }
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertCompleted(SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SagaFlow.resumePayment(engine, id, stepId, PaymentResult.DECLINED));
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertCompleted(saved);
            assertEquals(5, saved.getStateList().size());
            assertEquals(ExecutionStatus.FA, saved.getStateList().get(1).getStatus());
            assertEquals(ExecutionStatus.SU, saved.getStateMap().get(stepId).getStatus());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);

            assertEquals(ExecutionStatus.SU, engine.compensate(id, null).getCompensationStatus());
            assertEquals(ExecutionStatus.SU, engine.compensate(id, null).getCompensationStatus());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A", "refund/A", "release/A"), calls);
        }
    }

    @Test
    void secondDeclineOnlyReleasesInventoryOnce() {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance declined = SagaFlow.resumePayment(engine, id, stepId, PaymentResult.DECLINED);
            assertFalse(declined.isRunning());
            assertNotEquals(ExecutionStatus.SU, declined.getStatus());
            assertEquals(ExecutionStatus.SU, declined.getCompensationStatus());
            assertEquals(ExecutionStatus.FA, declined.getStateMap().get(stepId).getStatus());
            SagaFlow.resumePayment(engine, id, stepId, PaymentResult.DECLINED);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID));
            assertEquals(ExecutionStatus.SU, engine.forward(id, null).getCompensationStatus());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "release/A"), calls);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentResult.class,
            names = {"PAID", "DECLINED"})
    void reconcileTheFirstChargeBeforeOfferingAnotherCard(PaymentResult reconciled) {
        result = PaymentResult.UNKNOWN;
        StateMachineInstance unknown = checkout(ExecutionStatus.UN);
        String id = unknown.getId();
        String stepId = last(unknown).getId();
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.UN, saved.getStatus());
            assertEquals(ExecutionStatus.UN, last(saved).getStatus());
            assertEquals(ExecutionStatus.UN, engine.forward(id, null).getStatus());
            assertThrows(EngineExecutionException.class, () -> engine.compensate(id, null));
            assertEquals(2, saved.getStateList().size());
            assertEquals(Arrays.asList("reserve/A", "pay/A"), calls);
            StateMachineInstance resumed = SagaFlow.resumePayment(engine, id, stepId, reconciled);
            if (reconciled == PaymentResult.PAID) {
                assertCompleted(resumed);
                assertEquals(Arrays.asList("reserve/A", "pay/A", "create/A"), calls);
            } else {
                String nextId = last(resumed).getId();
                assertNotEquals(stepId, nextId);
                assertWaiting(resumed, nextId);
                // A late success for the first card must never satisfy the second attempt.
                assertThrows(
                        IllegalArgumentException.class,
                        () -> SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID));
                assertWaiting(engine.reloadStateMachineInstance(id), nextId);
                assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);
                assertCompleted(SagaFlow.resumePayment(engine, id, nextId, PaymentResult.PAID));
                assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);
            }
        }
    }

    @Test
    void aLostPaymentResponseRequiresReconciliationBeforeCreatingTheOrder() {
        responseLost = true;
        StateMachineInstance unknown = checkout(ExecutionStatus.UN);
        String id = unknown.getId();
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertEquals(Arrays.asList("reserve/A", "pay/A"), calls);
            assertCompleted(SagaFlow.resumePayment(engine, id, last(unknown).getId(), PaymentResult.PAID));
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertCompleted(saved);
            assertNull(saved.getStateList().get(1).getException());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "create/A"), calls);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SU", "FA"})
    void inconsistentPaymentEvidenceCannotDispatchOrAcknowledgeARedelivery(String status) {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        // Simulate an incomplete or contradictory record left by an older writer.
        boolean paid = "SU".equals(status);
        assertEquals(
                1,
                new JdbcTemplate(database)
                        .update(
                                "update seata_state_inst set status = ?, output_params = ? where machine_inst_id = ? and id = ?",
                                status,
                                paid ? null : "true",
                                id,
                                stepId));
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
            assertThrows(ForwardInvalidException.class, () -> engine.skipAndForward(id, null));
            PaymentResult sameStatus = paid ? PaymentResult.PAID : PaymentResult.DECLINED;
            assertThrows(IllegalArgumentException.class, () -> SagaFlow.resumePayment(engine, id, stepId, sameStatus));
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.WA, saved.getStatus());
            assertEquals(stepId, last(saved).getId());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateStepDoesNotCommitTheClaimEvenIfRollbackFails(boolean rollbackFails) throws SQLException {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        StateInstance step = last(waiting);
        JdbcTemplate jdbc = new JdbcTemplate(database);
        String versionSql = "select gmt_updated from seata_state_machine_inst";
        Timestamp version = jdbc.queryForObject(versionSql, Timestamp.class);
        waiting.setGmtUpdated(version);
        ProcessContext context = new ProcessContextImpl();
        StateInstruction instruction = new StateInstruction();
        instruction.setTemporaryState(waiting.getStateMachine().getStates().get(step.getName()));
        context.setInstruction(instruction);

        DbAndReportTcStateLogStore logs = new DbAndReportTcStateLogStore();
        logs.setDbType("H2");
        logs.setTablePrefix("seata_");
        DataSource source = mock(DataSource.class);
        logs.setDataSource(source);
        try (Connection physical = database.getConnection()) {
            Connection connection = mock(Connection.class, delegatesTo(physical));
            when(source.getConnection()).thenReturn(connection);
            if (rollbackFails) {
                doThrow(new SQLException("rollback failed")).when(connection).rollback();
            }

            // Reusing the existing step id makes the insert fail after the version update.
            StoreException failure = assertThrows(StoreException.class, () -> logs.recordStateStarted(step, context));
            assertEquals(version, jdbc.queryForObject(versionSql, Timestamp.class));
            assertFalse(jdbc.queryForObject("select is_running from seata_state_machine_inst", Boolean.class));
            assertEquals(
                    waiting.getStateList().size(),
                    jdbc.queryForObject("select count(*) from seata_state_inst", Integer.class));
            SQLException duplicate = (SQLException) failure.getCause();
            assertEquals("23505", duplicate.getSQLState());
            assertEquals(rollbackFails ? 1 : 0, duplicate.getSuppressed().length);
            if (rollbackFails) {
                assertEquals("rollback failed", duplicate.getSuppressed()[0].getMessage());
            }
        }
    }

    @Test
    void anEarlyNotificationCannotTakeOverAnActiveDebit() {
        result = PaymentResult.PAID;
        try (AnnotationConfigApplicationContext callback = start()) {
            StateMachineEngine receiver = callback.getBean(StateMachineEngine.class);
            DbAndReportTcStateLogStore sender = new DbAndReportTcStateLogStore() {
                @Override
                public void recordStateStarted(StateInstance step, ProcessContext context) {
                    super.recordStateStarted(step, context);
                    if ("account.pay".equals(step.getName())) {
                        String id = step.getMachineInstanceId();
                        calls.add("early-decline");
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> SagaFlow.resumePayment(receiver, id, step.getId(), PaymentResult.DECLINED));
                        assertEquals(
                                ExecutionStatus.RU,
                                last(receiver.reloadStateMachineInstance(id)).getStatus());
                    }
                }
            };
            try (AnnotationConfigApplicationContext context = start(sender)) {
                context.getBean(Checkout.class).placeOrder("A");
            }
        }
        assertEquals(Arrays.asList("reserve/A", "early-decline", "pay/A", "create/A"), calls);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumeAfterSavingTheCallbackButLosingTheDispatch(boolean redelivery) {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        DbAndReportTcStateLogStore stopped = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateMachineRestarted(StateMachineInstance instance, ProcessContext context) {
                throw new EngineExecutionException("lost dispatch");
            }
        };
        try (AnnotationConfigApplicationContext context = start(stopped)) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertThrows(
                    EngineExecutionException.class,
                    () -> SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID));
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);
        }
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.WA, saved.getStatus());
            assertEquals(ExecutionStatus.SU, last(saved).getStatus());
            // An old dispatch for the first card cannot claim the second card's continuation.
            String originalAttempt = saved.getStateList().get(1).getId();
            assertThrows(IllegalArgumentException.class, () -> engine.forwardFrom(id, ""));
            assertEquals(
                    ExecutionStatus.WA, engine.forwardFrom(id, originalAttempt).getStatus());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);
            assertCompleted(
                    redelivery
                            ? SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID)
                            : engine.forward(id, null));
            assertCompleted(SagaFlow.resumePayment(engine, id, stepId, PaymentResult.PAID));
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentResult.class,
            names = {"PAID", "DECLINED"})
    void redeliveryCanRecoverAnExpiredClaimBeforeTheNextStepStarts(PaymentResult decision) {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        DbAndReportTcStateLogStore lostDispatch = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateMachineRestarted(StateMachineInstance instance, ProcessContext context) {
                super.recordStateMachineRestarted(instance, context);
                throw new EngineExecutionException("lost dispatch after claiming the machine");
            }
        };
        try (AnnotationConfigApplicationContext context = start(lostDispatch)) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            assertThrows(EngineExecutionException.class, () -> SagaFlow.resumePayment(engine, id, stepId, decision));
        }
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            StateMachineInstance claimed = engine.reloadStateMachineInstance(id);
            assertEquals(ExecutionStatus.RU, claimed.getStatus());
            assertTrue(claimed.isRunning());
            assertEquals(stepId, last(claimed).getId());
            assertEquals(
                    decision.isPaid() ? ExecutionStatus.SU : ExecutionStatus.FA,
                    last(claimed).getStatus());
            assertEquals(decision.isPaid(), last(claimed).getOutputParams());

            StateMachineInstance active = SagaFlow.resumePayment(engine, id, stepId, decision);
            assertTrue(active.isRunning());
            assertEquals(claimed.getGmtUpdated(), active.getGmtUpdated());
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A"), calls);

            expireHeartbeat(id);
            StateMachineInstance resumed = SagaFlow.resumePayment(engine, id, stepId, decision);
            assertFalse(resumed.isRunning());
            if (decision.isPaid()) {
                assertCompleted(resumed);
            } else {
                assertNotEquals(ExecutionStatus.SU, resumed.getStatus());
                assertEquals(ExecutionStatus.SU, resumed.getCompensationStatus());
            }
            SagaFlow.resumePayment(engine, id, stepId, decision);
            assertEquals(5, engine.reloadStateMachineInstance(id).getStateList().size());
            String expected = decision.isPaid() ? "create/A" : "release/A";
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", expected), calls);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentResult.class,
            names = {"PAID", "DECLINED"})
    void compensationFinishedBeforeTheMachineUpdateWasLost(PaymentResult decision) {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        DbAndReportTcStateLogStore lostUpdate = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateMachineFinished(StateMachineInstance instance, ProcessContext context) {
                if (instance.getCompensationStatus() == null) {
                    super.recordStateMachineFinished(instance, context);
                } else {
                    clearUp(context);
                }
            }
        };
        try (AnnotationConfigApplicationContext context = start(lostUpdate)) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            SagaFlow.resumePayment(engine, id, last(waiting).getId(), decision);
            if (decision == PaymentResult.PAID) {
                engine.compensate(id, null);
            }
        }
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            expireHeartbeat(id);
            assertThrows(EngineExecutionException.class, () -> engine.forward(id, null));
            assertEquals(ExecutionStatus.SU, engine.compensate(id, null).getCompensationStatus());
            assertEquals(ExecutionStatus.SU, engine.forward(id, null).getCompensationStatus());
            assertEquals(
                    decision == PaymentResult.PAID
                            ? Arrays.asList("reserve/A", "pay/A", "card/A", "create/A", "refund/A", "release/A")
                            : Arrays.asList("reserve/A", "pay/A", "card/A", "release/A"),
                    calls);
        }
    }

    @Test
    void aSlowerCallbackHostCannotMoveTheCreateStepBeforeTheWait() {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        try (AnnotationConfigApplicationContext context = start(new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateMachineFinished(StateMachineInstance instance, ProcessContext context) {
                clearUp(context);
            }
        })) {
            assertCompleted(SagaFlow.resumePayment(
                    context.getBean(StateMachineEngine.class), id, last(waiting).getId(), PaymentResult.PAID));
        }
        JdbcTemplate jdbc = new JdbcTemplate(database);
        assertEquals(
                1,
                jdbc.update(
                        "update seata_state_inst set gmt_started = ? where machine_inst_id = ? and name = 'orders.create'",
                        new Timestamp(waiting.getGmtStarted().getTime() - 1000),
                        id));
        expireHeartbeat(id);
        try (AnnotationConfigApplicationContext context = start()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            // Even with an expired claim, a payment notification cannot take over the later create step.
            StateMachineInstance duplicate =
                    SagaFlow.resumePayment(engine, id, last(waiting).getId(), PaymentResult.PAID);
            assertEquals(ExecutionStatus.RU, duplicate.getStatus());
            assertEquals("orders.create", last(duplicate).getName());
            assertCompleted(engine.forward(id, null));
            assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);
        }
    }

    private void expireHeartbeat(String id) {
        assertEquals(
                1,
                new JdbcTemplate(database)
                        .update(
                                "update seata_state_machine_inst set gmt_updated = ? where id = ?",
                                new Timestamp(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)),
                                id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders.reserve", "account.pay"})
    void previousWorkerMustNotStartAStepAfterTakeover(String pausedStep) throws Exception {
        CountDownLatch beforeStep = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        result = PaymentResult.PAID;
        DbAndReportTcStateLogStore paused = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateStarted(StateInstance step, ProcessContext context) {
                if (pausedStep.equals(step.getName())) {
                    beforeStep.countDown();
                    try {
                        assertTrue(resume.await(15, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ex);
                    }
                }
                super.recordStateStarted(step, context);
            }
        };
        try (AnnotationConfigApplicationContext first = start(paused);
                AnnotationConfigApplicationContext second = start()) {
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                Future<?> stale =
                        worker.submit(() -> assertThrows(RuntimeException.class, () -> first.getBean(Checkout.class)
                                .placeOrder("A")));
                assertTrue(beforeStep.await(10, TimeUnit.SECONDS));
                String id = new JdbcTemplate(database)
                        .queryForObject("select id from seata_state_machine_inst", String.class);
                StateMachineEngine engine = second.getBean(StateMachineEngine.class);
                assertThrows(EngineExecutionException.class, () -> engine.forward(id, null));
                if ("orders.reserve".equals(pausedStep)) {
                    assertTrue(calls.isEmpty());
                    assertTrue(
                            engine.reloadStateMachineInstance(id).getStateList().isEmpty());
                } else {
                    assertEquals(Arrays.asList("reserve/A"), calls);
                }
                expireHeartbeat(id);
                assertCompleted(engine.forward(id, null));
                resume.countDown();
                stale.get(10, TimeUnit.SECONDS);
                StateMachineInstance saved = engine.reloadStateMachineInstance(id);
                assertCompleted(saved);
                assertEquals(3, saved.getStateList().size());
                assertEquals(Arrays.asList("reserve/A", "pay/A", "create/A"), calls);
            } finally {
                resume.countDown();
                worker.shutdownNow();
            }
        }
    }

    @RepeatedTest(5)
    void twoWorkersReadingTheSameWaitingStepCanOnlyCreateOneOrder() throws Exception {
        StateMachineInstance waiting = checkout(ExecutionStatus.WA);
        String id = waiting.getId();
        String stepId = last(waiting).getId();
        CountDownLatch reads = new CountDownLatch(2);
        try (AnnotationConfigApplicationContext first = start(synchronizedReads(reads));
                AnnotationConfigApplicationContext second = start(synchronizedReads(reads))) {
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                Future<Boolean> firstResult = workers.submit(() -> confirm(first, id, stepId));
                Future<Boolean> secondResult = workers.submit(() -> confirm(second, id, stepId));
                boolean one = firstResult.get(15, TimeUnit.SECONDS);
                boolean two = secondResult.get(15, TimeUnit.SECONDS);
                assertTrue(one || two);
                assertEquals(0, reads.getCount());
                assertCompleted(first.getBean(StateMachineEngine.class).reloadStateMachineInstance(id));
                assertEquals(Arrays.asList("reserve/A", "pay/A", "card/A", "create/A"), calls);
            } finally {
                workers.shutdownNow();
            }
        }
    }

    private static boolean confirm(AnnotationConfigApplicationContext context, String id, String stepId) {
        try {
            return SagaFlow.resumePayment(context.getBean(StateMachineEngine.class), id, stepId, PaymentResult.PAID)
                            .getStatus()
                    == ExecutionStatus.SU;
        } catch (EngineExecutionException alreadyClaimed) {
            return false;
        }
    }

    private static DbAndReportTcStateLogStore synchronizedReads(CountDownLatch reads) {
        return new DbAndReportTcStateLogStore() {
            @Override
            public boolean confirmPayment(StateInstance attempt, boolean paid) {
                // Both workers must have passed validation before either one writes to H2.
                assertEquals(ExecutionStatus.WA, attempt.getStatus());
                reads.countDown();
                try {
                    assertTrue(reads.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return super.confirmPayment(attempt, paid);
            }
        };
    }

    private StateMachineInstance checkout(ExecutionStatus expected) {
        try (AnnotationConfigApplicationContext context = start()) {
            Checkout checkout = context.getBean(Checkout.class);
            StateMachineInstance instance = assertThrows(SagaExecutionException.class, () -> checkout.placeOrder("A"))
                    .getInstance();
            assertEquals(expected, instance.getStatus());
            assertEquals(expected, last(instance).getStatus());
            assertFalse(instance.isRunning());
            assertNull(instance.getCompensationStatus());
            return instance;
        }
    }

    private static StateInstance last(StateMachineInstance instance) {
        List<StateInstance> steps = instance.getStateList();
        return steps.get(steps.size() - 1);
    }

    private static void assertWaiting(StateMachineInstance instance, String stepId) {
        assertEquals(ExecutionStatus.WA, instance.getStatus());
        assertFalse(instance.isRunning());
        assertNull(instance.getCompensationStatus());
        assertEquals(4, instance.getStateList().size());
        assertEquals(ExecutionStatus.FA, instance.getStateList().get(1).getStatus());
        assertEquals(stepId, last(instance).getId());
        assertEquals(ExecutionStatus.WA, last(instance).getStatus());
    }

    private static void assertCompleted(StateMachineInstance instance) {
        assertEquals(ExecutionStatus.SU, instance.getStatus());
        assertFalse(instance.isRunning());
        assertNull(instance.getCompensationStatus());
        assertEquals(ExecutionStatus.SU, last(instance).getStatus());
    }

    private AnnotationConfigApplicationContext start() {
        return start(new DbAndReportTcStateLogStore());
    }

    private AnnotationConfigApplicationContext start(DbAndReportTcStateLogStore logs) {
        DbStateMachineConfig config = new DbStateMachineConfig();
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
        context.registerBean(Account.class, Account::new);
        context.registerBean(Orders.class, Orders::new);
        context.register(Beans.class);
        context.refresh();
        return context;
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
        private final Account account;
        private final Orders orders;

        public Checkout(Account account, Orders orders) {
            this.account = account;
            this.orders = orders;
        }

        @Saga(name = "PaymentGuard", version = "1")
        public void guard(String id) {
            orders.reserve(id);
            if (!account.pay(id).isPaid()) {
                return;
            }
            orders.create(id);
        }

        @Saga(name = "PayWithAnotherCard", version = "1", requestAsBusinessKey = true)
        public void placeOrder(String id) {
            orders.reserve(id);
            if (!account.pay(id).isPaid()) {
                orders.requestAnotherCard(id);
                SagaFlow.awaitPayment();
            }
            orders.create(id);
        }
    }

    public class Account {
        @SagaStep(compensate = "refund")
        public PaymentResult pay(String id) {
            calls.add("pay/" + id);
            if (responseLost) {
                throw new IllegalStateException(new SocketTimeoutException("Payment response timed out"));
            }
            return result;
        }

        public void refund(String id) {
            calls.add("refund/" + id);
        }
    }

    public class Orders {
        @SagaStep(compensate = "release")
        public void reserve(String id) {
            calls.add("reserve/" + id);
        }

        public void release(String id) {
            calls.add("release/" + id);
        }

        @SagaStep
        public void requestAnotherCard(String id) {
            calls.add("card/" + id);
        }

        @SagaStep
        public void create(String id) {
            calls.add("create/" + id);
        }
    }
}
