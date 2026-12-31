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
import org.apache.seata.saga.engine.annotation.PaymentResult;
import org.apache.seata.saga.engine.annotation.Saga;
import org.apache.seata.saga.engine.annotation.SagaExecutionException;
import org.apache.seata.saga.engine.annotation.SagaFlow;
import org.apache.seata.saga.engine.annotation.SagaStep;
import org.apache.seata.saga.engine.config.DbStateMachineConfig;
import org.apache.seata.saga.engine.exception.ForwardInvalidException;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.engine.store.db.DbAndReportTcStateLogStore;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AnnotatedSagaProcessCrashTest {

    enum Scenario {
        NO_REPLAY_PERMISSION,
        IDEMPOTENT,
        FALSE_IDEMPOTENCY_CLAIM,
        SUCCESS_ALREADY_LOGGED,
        DECLINED_ROLLBACK,
        DECLINED_ANOTHER_CARD,
        RECONCILE_DEBIT,
        WAITING_FOR_CARD;

        boolean declaresIdempotency() {
            return this == IDEMPOTENT || this == FALSE_IDEMPOTENCY_CLAIM;
        }

        boolean declined() {
            return this == DECLINED_ROLLBACK || this == DECLINED_ANOTHER_CARD || this == WAITING_FOR_CARD;
        }

        boolean paymentLogged() {
            return this == SUCCESS_ALREADY_LOGGED || declined();
        }
    }

    enum Checkpoint {
        DEBIT_COMMITTED,
        PAYMENT_LOGGED
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void recoverAfterWorkerExit(Scenario scenario, @TempDir Path directory) throws Exception {
        String url = "jdbc:h2:file:" + directory.resolve("checkout").toAbsolutePath()
                + ";WRITE_DELAY=0;FILE_LOCK=FS;DB_CLOSE_ON_EXIT=FALSE";
        runUntilCrash(directory, url, scenario);

        DataSource database = new DriverManagerDataSource(url, "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(database);
        try (Connection keepOpen = database.getConnection();
                // A repeated debit would now succeed even when the worker saw a decline.
                AnnotationConfigApplicationContext context = start(database, false, ignored -> {})) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            String id = jdbc.queryForObject("select id from seata_state_machine_inst", String.class);
            StateMachineInstance saved = engine.reloadStateMachineInstance(id);
            if (scenario == Scenario.WAITING_FOR_CARD) {
                assertEquals(ExecutionStatus.WA, saved.getStatus());
                assertEquals(4, saved.getStateList().size());
                String waitId = saved.getStateList().get(3).getId();
                assertEquals(ExecutionStatus.WA, engine.forward(id, null).getStatus());
                assertLedger(jdbc, 0, "stock/A", "pay/A", "card/A");
                // The customer pays outside the Saga. The notification only resumes the common tail.
                jdbc.update("insert into debits(order_id) values ('A')");
                assertEquals(
                        ExecutionStatus.SU,
                        SagaFlow.resumePayment(engine, id, waitId, PaymentResult.PAID)
                                .getStatus());
                SagaFlow.resumePayment(engine, id, waitId, PaymentResult.PAID);
                assertLedger(jdbc, 1, "stock/A", "pay/A", "card/A", "create/A");
                return;
            }
            assertEquals(ExecutionStatus.RU, saved.getStatus());
            assertEquals(2, saved.getStateList().size());
            assertEquals(ExecutionStatus.SU, saved.getStateList().get(0).getStatus());
            StateInstance payment = saved.getStateList().get(1);
            String action = scenario.declaresIdempotency() ? "steps.replayablePay" : "steps.pay";
            assertEquals(scenario == Scenario.RECONCILE_DEBIT ? "steps.charge" : action, payment.getName());
            if (scenario.paymentLogged()) {
                assertEquals(scenario.declined() ? ExecutionStatus.FA : ExecutionStatus.SU, payment.getStatus());
                assertEquals(!scenario.declined(), payment.getOutputParams());
            } else {
                assertEquals(ExecutionStatus.RU, payment.getStatus());
                assertNull(payment.getOutputParams());
            }
            assertLedger(jdbc, scenario.declined() ? 0 : 1, "stock/A", "pay/A");

            // Age only the machine heartbeat. Changing one step's start time would reorder the history.
            DbStateMachineConfig recovery = context.getBean(DbStateMachineConfig.class);
            recovery.setServiceInvokeTimeout(0);
            Timestamp expired = new Timestamp(System.currentTimeMillis() - recovery.getTransOperationTimeout() - 1000);
            assertEquals(1, jdbc.update("update seata_state_machine_inst set gmt_updated=? where id=?", expired, id));

            if (scenario == Scenario.RECONCILE_DEBIT) {
                assertEquals(ExecutionStatus.RU, engine.forward(id, null).getStatus());
                assertLedger(jdbc, 1, "stock/A", "pay/A");
                StateMachineInstance resolved = SagaFlow.resumePayment(engine, id, payment.getId(), PaymentResult.PAID);
                assertEquals(ExecutionStatus.SU, resolved.getStatus());
                assertLedger(jdbc, 1, "stock/A", "pay/A", "create/A");
                return;
            }
            if (scenario == Scenario.NO_REPLAY_PERMISSION) {
                assertThrows(ForwardInvalidException.class, () -> engine.forward(id, null));
                assertLedger(jdbc, 1, "stock/A", "pay/A");
                StateMachineInstance stopped = engine.reloadStateMachineInstance(id);
                assertNull(stopped.getCompensationStatus());
                assertEquals(2, stopped.getStateList().size());
                assertEquals(ExecutionStatus.RU, stopped.getStateList().get(1).getStatus());
                return;
            }
            StateMachineInstance resumed = engine.forward(id, null);
            assertEquals(id, resumed.getId());
            boolean rollback = scenario == Scenario.DECLINED_ROLLBACK;
            assertEquals(rollback ? ExecutionStatus.UN : ExecutionStatus.SU, resumed.getStatus());
            assertEquals(rollback ? ExecutionStatus.SU : null, resumed.getCompensationStatus());
            StateMachineInstance finished = engine.reloadStateMachineInstance(id);
            assertEquals(resumed.getStatus(), finished.getStatus());
            assertEquals(resumed.getCompensationStatus(), finished.getCompensationStatus());
            if (scenario.declined()) {
                assertEquals(ExecutionStatus.FA, finished.getStateList().get(1).getStatus());
                assertEquals(Boolean.FALSE, finished.getStateList().get(1).getOutputParams());
                assertLedger(jdbc, 0, "stock/A", "pay/A", rollback ? "release/A" : "card/A");
            } else if (scenario.paymentLogged()) {
                assertLedger(jdbc, 1, "stock/A", "pay/A", "create/A");
            } else {
                // An annotation permits replay. Only the account's unique key can prevent a second debit.
                int debits = scenario == Scenario.IDEMPOTENT ? 1 : 2;
                assertLedger(jdbc, debits, "stock/A", "pay/A", "pay/A", "create/A");
            }
        }
    }

    private static void assertLedger(JdbcTemplate jdbc, int debits, String... calls) {
        assertEquals(Arrays.asList(calls), jdbc.queryForList("select action from calls order by seq", String.class));
        assertEquals(debits, jdbc.queryForObject("select count(*) from debits where order_id='A'", Integer.class));
    }

    private static void runUntilCrash(Path directory, String url, Scenario scenario) throws Exception {
        Path log = directory.resolve("worker.log");
        Process worker = new ProcessBuilder(
                        Paths.get(System.getProperty("java.home"), "bin", "java")
                                .toString(),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        Worker.class.getName(),
                        url,
                        scenario.name())
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            if (!worker.waitFor(45, TimeUnit.SECONDS)) {
                throw new AssertionError("Worker did not reach the crash point");
            }
            if (worker.exitValue() != Worker.CRASH) {
                throw new AssertionError(
                        "Worker exited with " + worker.exitValue() + "\n" + String.join("\n", Files.readAllLines(log)));
            }
        } finally {
            if (worker.isAlive()) {
                worker.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    // Only this disposable JVM may halt. The parent opens the files after the OS has released them.
    public static class Worker {
        static final int CRASH = 72;

        public static void main(String[] args) throws Exception {
            DataSource database = new DriverManagerDataSource(args[0], "sa", "");
            Scenario scenario = Scenario.valueOf(args[1]);
            Checkpoint stop = scenario.paymentLogged() ? Checkpoint.PAYMENT_LOGGED : Checkpoint.DEBIT_COMMITTED;
            try (Connection keepOpen = database.getConnection()) {
                new ResourceDatabasePopulator(new ClassPathResource("saga/sql/h2_init.sql")).execute(database);
                JdbcTemplate jdbc = new JdbcTemplate(database);
                jdbc.execute("create table calls (seq identity, action varchar(128))");
                String key = scenario == Scenario.IDEMPOTENT ? " primary key" : "";
                jdbc.execute("create table debits (order_id varchar(128)" + key + ")");
                try (AnnotationConfigApplicationContext context = start(database, scenario.declined(), point -> {
                    if (point == stop) {
                        Runtime.getRuntime().halt(CRASH);
                    }
                })) {
                    Checkout checkout = context.getBean(Checkout.class);
                    if (scenario == Scenario.WAITING_FOR_CARD || scenario == Scenario.RECONCILE_DEBIT) {
                        try {
                            checkout.waitForAnotherCard("A");
                        } catch (SagaExecutionException e) {
                            if (e.getInstance().getStatus() != ExecutionStatus.WA) {
                                throw e;
                            }
                            Runtime.getRuntime().halt(CRASH);
                        }
                    } else if (scenario.declaresIdempotency()) {
                        checkout.replayableOrder("A");
                    } else if (scenario == Scenario.DECLINED_ANOTHER_CARD) {
                        checkout.orderWithAnotherCard("A");
                    } else {
                        checkout.order("A");
                    }
                }
            }
            throw new AssertionError("Crash point was never reached");
        }
    }

    private static AnnotationConfigApplicationContext start(
            DataSource database, boolean declinePayment, Consumer<Checkpoint> checkpoint) {
        DbStateMachineConfig config = new DbStateMachineConfig();
        config.setDataSource(database);
        config.setResources(new String[0]);
        config.setEnableAsync(false);
        DbAndReportTcStateLogStore logs = new DbAndReportTcStateLogStore() {
            @Override
            public void recordStateFinished(StateInstance step, ProcessContext context) {
                super.recordStateFinished(step, context);
                if ("steps.pay".equals(step.getName()) && step.getOutputParams() instanceof Boolean) {
                    checkpoint.accept(Checkpoint.PAYMENT_LOGGED);
                }
            }
        };
        logs.setDataSource(database);
        logs.setDbType("H2");
        logs.setTablePrefix(config.getTablePrefix());
        logs.setDefaultTenantId(config.getDefaultTenantId());
        logs.setSeqGenerator(config.getSeqGenerator());
        config.setStateLogStore(logs);

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(DbStateMachineConfig.class, () -> config);
        context.registerBean(ProcessCtrlStateMachineEngine.class, () -> {
            ProcessCtrlStateMachineEngine engine = new ProcessCtrlStateMachineEngine();
            engine.setStateMachineConfig(config);
            return engine;
        });
        context.registerBean(Steps.class, () -> new Steps(new JdbcTemplate(database), declinePayment, checkpoint));
        context.register(Beans.class);
        context.refresh();
        return context;
    }

    @Configuration
    @EnableSagaOrchestration
    @Import(Checkout.class)
    static class Beans {}

    public static class Checkout {
        private final Steps steps;

        public Checkout(Steps steps) {
            this.steps = steps;
        }

        @Saga(name = "Checkout", version = "1")
        public void order(String id) {
            steps.reserve(id);
            if (!steps.pay(id)) {
                SagaFlow.rollback();
                return;
            }
            steps.create(id);
        }

        @Saga(name = "AnotherCardCheckout", version = "1")
        public void orderWithAnotherCard(String id) {
            steps.reserve(id);
            if (!steps.pay(id)) {
                steps.requestAnotherCard(id);
                return;
            }
            steps.create(id);
        }

        @Saga(name = "AnotherCardCheckout", version = "2")
        public void waitForAnotherCard(String id) {
            steps.reserve(id);
            if (!steps.charge(id).isPaid()) {
                steps.requestAnotherCard(id);
                SagaFlow.awaitPayment();
            }
            steps.create(id);
        }

        @Saga(name = "ReplayableCheckout", version = "1")
        public void replayableOrder(String id) {
            steps.reserve(id);
            steps.replayablePay(id);
            steps.create(id);
        }
    }

    public static class Steps {
        private final JdbcTemplate jdbc;
        private final boolean declinePayment;
        private final Consumer<Checkpoint> checkpoint;

        Steps(JdbcTemplate jdbc, boolean declinePayment, Consumer<Checkpoint> checkpoint) {
            this.jdbc = jdbc;
            this.declinePayment = declinePayment;
            this.checkpoint = checkpoint;
        }

        @SagaStep(compensate = "release")
        public void reserve(String id) {
            jdbc.update("insert into calls(action) values (?)", "stock/" + id);
        }

        public void release(String id) {
            jdbc.update("insert into calls(action) values (?)", "release/" + id);
        }

        @SagaStep
        public void requestAnotherCard(String id) {
            jdbc.update("insert into calls(action) values (?)", "card/" + id);
        }

        @SagaStep
        public PaymentResult charge(String id) {
            return pay(id) ? PaymentResult.PAID : PaymentResult.DECLINED;
        }

        @SagaStep(idempotent = true)
        public boolean replayablePay(String id) {
            return pay(id);
        }

        @SagaStep
        public boolean pay(String id) {
            jdbc.update("insert into calls(action) values (?)", "pay/" + id);
            if (declinePayment) {
                return false;
            }
            try {
                // Auto-commit on a separate connection models a debit outside the engine's log transaction.
                jdbc.update("insert into debits(order_id) values (?)", id);
            } catch (DuplicateKeyException alreadyPaid) {
                return true;
            }
            checkpoint.accept(Checkpoint.DEBIT_COMMITTED);
            return true;
        }

        @SagaStep
        public void create(String id) {
            jdbc.update("insert into calls(action) values (?)", "create/" + id);
        }
    }
}
