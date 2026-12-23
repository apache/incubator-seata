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

import com.example.saga.Order;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.builder.Outcome;
import org.apache.seata.saga.engine.builder.Saga;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.engine.config.DbStateMachineConfig;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.engine.store.db.DbAndReportTcStateLogStore;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaSagaRecoveryTest {

    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2)
            .addScript("classpath:saga/sql/h2_init.sql")
            .build();

    @AfterEach
    void shutDownDatabase() {
        database.shutdown();
    }

    @Test
    void forwardUsesTheOriginalJavaDefinitionAndRestoresItsInputAfterRestart() {
        JdbcTemplate jdbc = new JdbcTemplate(database);
        List<String> calls = new ArrayList<>();
        String instanceId;
        String definitionId;
        try (GenericApplicationContext context = startApplication()) {
            assertNotNull(context.getBean(DbStateMachineConfig.class).getStateLangStore());
            SagaFactory factory = new SagaFactory(context.getBean(StateMachineEngine.class));
            Saga<Order> v1 = registerOrder(factory, "1", calls, true);
            StateMachineInstance failed = v1.execute(new Order("A"));
            assertEquals(ExecutionStatus.UN, failed.getStatus());
            assertTrue(failed.getException() instanceof Order.PaymentUnavailable);
            assertEquals(Arrays.asList("stock/1/A", "pay/1/A", "pay/1/A"), calls);
            instanceId = failed.getId();
            definitionId = failed.getMachineId();
            assertEquals(
                    definitionId,
                    jdbc.queryForObject(
                            "select machine_id from seata_state_machine_inst where id = ?", String.class, instanceId));
        }

        tieStepTimesInReverseIdOrder(instanceId);
        calls.clear();
        try (GenericApplicationContext context = startApplication()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            registerOrder(new SagaFactory(engine), "2", calls, false);
            StateMachineInstance logged =
                    engine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(instanceId);
            assertEquals(Exception.class, logged.getException().getClass());
            assertTrue(logged.getException().getMessage().contains(Order.PaymentUnavailable.class.getName()));
            assertTrue(logged.getStateList().stream()
                    .anyMatch(step -> "pay".equals(step.getName())
                            && step.getException().getMessage().contains("Payment service unavailable")));
            EngineExecutionException missing =
                    assertThrows(EngineExecutionException.class, () -> engine.forward(instanceId, null));
            assertTrue(missing.getMessage().contains(definitionId), missing.getMessage());
            assertTrue(calls.isEmpty());
        }

        try (GenericApplicationContext context = startApplication()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            SagaFactory factory = new SagaFactory(engine);
            registerOrder(factory, "1", calls, false);
            Saga<Order> v2 = registerOrder(factory, "2", calls, false);
            StateMachineInstance resumed = engine.forward(instanceId, null);
            assertEquals(ExecutionStatus.SU, resumed.getStatus());
            assertEquals(instanceId, resumed.getId());
            assertEquals(definitionId, resumed.getMachineId());
            assertEquals(Arrays.asList("pay/1/A", "create/1/A"), calls);

            StateMachineInstance next = v2.execute(new Order("B"));
            assertEquals(ExecutionStatus.SU, next.getStatus());
            assertNotEquals(definitionId, next.getMachineId());
            assertEquals(Arrays.asList("pay/1/A", "create/1/A", "stock/2/B", "pay/2/B", "create/2/B"), calls);
            assertEquals(
                    Integer.valueOf(0),
                    jdbc.queryForObject("select count(*) from seata_state_machine_def", Integer.class));
        }
    }

    @Test
    void explicitCompensationAfterRestartRebindsTheOriginalActions() {
        List<String> calls = new ArrayList<>();
        String instanceId;
        try (GenericApplicationContext context = startApplication()) {
            SagaFactory factory = new SagaFactory(context.getBean(StateMachineEngine.class));
            StateMachineInstance failed =
                    registerOrder(factory, "1", calls, true).execute(new Order("A"));
            assertEquals(ExecutionStatus.UN, failed.getStatus());
            assertEquals(Arrays.asList("stock/1/A", "pay/1/A", "pay/1/A"), calls);
            instanceId = failed.getId();
        }

        tieStepTimesInReverseIdOrder(instanceId);
        calls.clear();
        try (GenericApplicationContext context = startApplication()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            SagaFactory factory = new SagaFactory(engine);
            registerOrder(factory, "1", calls, false);
            registerOrder(factory, "2", calls, false);
            // A reconciler has confirmed the debit and explicitly requested compensation.
            StateMachineInstance reversed = engine.compensate(instanceId, null);
            assertEquals(ExecutionStatus.SU, reversed.getCompensationStatus());
            assertEquals(Arrays.asList("refund/1/A", "restore/1/A"), calls);
        }
    }

    @Test
    void unconfirmedPaymentStopsBeforeOrderCreationAndRetainsFalseAfterRestart() {
        List<String> calls = new ArrayList<>();
        String instanceId;
        try (GenericApplicationContext context = startApplication()) {
            SagaFactory factory = new SagaFactory(context.getBean(StateMachineEngine.class));
            Saga<Order> orders = factory.create("checkout", Order.class)
                    .version("1")
                    .step("pay")
                    .action(
                            order -> {
                                calls.add("pay/" + order.getId());
                                return false;
                            },
                            Boolean.TRUE::equals)
                    .compensateVoid(order -> calls.add("refund/" + order.getId()))
                    .step("create")
                    .actionVoid(order -> calls.add("create/" + order.getId()))
                    .build();

            StateMachineInstance stopped = orders.execute(new Order("A"));
            assertEquals(Collections.singletonList("pay/A"), calls);
            assertEquals(ExecutionStatus.UN, stopped.getStatus());
            assertNull(stopped.getCompensationStatus());
            assertEquals(Boolean.FALSE, stopped.getStateList().get(0).getOutputParams());
            instanceId = stopped.getId();
        }

        StateMachineInstance logged = readAfterRestart(instanceId);
        assertEquals(ExecutionStatus.UN, logged.getStatus());
        assertEquals(1, logged.getStateList().size());
        assertEquals("pay", logged.getStateList().get(0).getName());
        assertEquals(ExecutionStatus.UN, logged.getStateList().get(0).getStatus());
        assertEquals(Boolean.FALSE, logged.getStateList().get(0).getOutputParams());
    }

    @Test
    void rejectedPaymentRetainsFalseAndOnlyStockWasCompensatedAfterRestart() {
        List<String> calls = new ArrayList<>();
        StateMachineInstance logged = executeAndReloadPayment(Outcome.REJECTED_AND_COMPENSATE, calls);

        assertEquals(Arrays.asList("stock/A", "pay/A", "restore/A"), calls);
        assertNotEquals(ExecutionStatus.SU, logged.getStatus());
        assertEquals(ExecutionStatus.SU, logged.getCompensationStatus());
        assertEquals(ExecutionStatus.SU, step(logged, "stock").getCompensationStatus());
        StateInstance payment = step(logged, "pay");
        assertEquals(ExecutionStatus.FA, payment.getStatus());
        assertEquals(Boolean.FALSE, payment.getOutputParams());
        assertNull(payment.getCompensationStatus());

        // A late forward request must not charge an order after its stock was released.
        calls.clear();
        StateMachineInstance finished = forwardPayment(logged.getId(), Outcome.REJECTED_AND_COMPENSATE, calls);
        assertTrue(calls.isEmpty(), calls.toString());
        assertEquals(ExecutionStatus.SU, finished.getCompensationStatus());
        assertEquals(ExecutionStatus.FA, step(finished, "pay").getStatus());
    }

    @Test
    void unknownPaymentRetainsFalseAndLeavesStockReservedAfterRestart() {
        List<String> calls = new ArrayList<>();
        StateMachineInstance logged = executeAndReloadPayment(Outcome.UNKNOWN, calls);

        assertEquals(Arrays.asList("stock/A", "pay/A"), calls);
        assertEquals(ExecutionStatus.UN, logged.getStatus());
        assertNull(logged.getCompensationStatus());
        assertNull(step(logged, "stock").getCompensationStatus());
        StateInstance payment = step(logged, "pay");
        assertEquals(ExecutionStatus.UN, payment.getStatus());
        assertEquals(Boolean.FALSE, payment.getOutputParams());
        assertNull(payment.getCompensationStatus());

        calls.clear();
        StateMachineInstance resumed = forwardPayment(logged.getId(), Outcome.UNKNOWN, calls);
        assertEquals(Arrays.asList("pay/A", "create/A"), calls);
        assertEquals(ExecutionStatus.SU, resumed.getStatus());
        assertNull(resumed.getCompensationStatus());
    }

    private StateMachineInstance executeAndReloadPayment(Outcome onFalse, List<String> calls) {
        String instanceId;
        try (GenericApplicationContext context = startApplication()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            instanceId = paymentFlow(engine, onFalse, calls, false)
                    .execute(new Order("A"))
                    .getId();
        }
        return readAfterRestart(instanceId);
    }

    private StateMachineInstance forwardPayment(String id, Outcome onFalse, List<String> calls) {
        try (GenericApplicationContext context = startApplication()) {
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            paymentFlow(engine, onFalse, calls, true);
            return engine.forward(id, null);
        }
    }

    private Saga<Order> paymentFlow(StateMachineEngine engine, Outcome onFalse, List<String> calls, boolean confirmed) {
        return new SagaFactory(engine)
                .create("checkout", Order.class)
                .version("1")
                .step("stock")
                .actionVoid(order -> calls.add("stock/" + order.getId()))
                .compensateVoid(order -> calls.add("restore/" + order.getId()))
                .step("pay")
                .actionWithOutcome(
                        order -> {
                            calls.add("pay/" + order.getId());
                            return confirmed;
                        },
                        paid -> paid ? Outcome.SUCCEEDED : onFalse)
                .compensateVoid(order -> calls.add("refund/" + order.getId()))
                .step("create")
                .actionVoid(order -> calls.add("create/" + order.getId()))
                .build();
    }

    private static StateInstance step(StateMachineInstance instance, String name) {
        // Log entries with the same timestamp may be returned in ID order.
        return instance.getStateList().stream()
                .filter(state -> name.equals(state.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing step " + name));
    }

    @Test
    void applicationObjectRetainsIdentityDuringExecutionAndReloadsAsData() {
        Order created = new Order("created-A");
        String instanceId;
        try (GenericApplicationContext context = startApplication()) {
            SagaFactory factory = new SagaFactory(context.getBean(StateMachineEngine.class));
            Saga<Order> orders = factory.create("createOrder", Order.class)
                    .version("1")
                    .step("create")
                    .action(order -> created, result -> result == created)
                    .build();

            StateMachineInstance completed = orders.execute(new Order("A"));
            assertEquals(ExecutionStatus.SU, completed.getStatus());
            assertSame(created, completed.getStateList().get(0).getOutputParams());
            instanceId = completed.getId();
        }

        StateMachineInstance logged = readAfterRestart(instanceId);
        assertEquals(ExecutionStatus.SU, logged.getStatus());
        assertEquals(
                Collections.singletonMap("id", "created-A"),
                logged.getStateList().get(0).getOutputParams());
    }

    private void tieStepTimesInReverseIdOrder(String instanceId) {
        // With millisecond timestamps and random IDs the database can return pay before stock.
        JdbcTemplate jdbc = new JdbcTemplate(database);
        assertEquals(
                2,
                jdbc.update(
                        "update seata_state_inst set gmt_started = current_timestamp, "
                                + "id = case name when 'stock' then '2' else '1' end where machine_inst_id = ?",
                        instanceId));
        assertEquals(
                Arrays.asList("pay", "stock"),
                jdbc.queryForList(
                        "select name from seata_state_inst where machine_inst_id = ? order by gmt_started, id",
                        String.class,
                        instanceId));
    }

    private StateMachineInstance readAfterRestart(String instanceId) {
        try (GenericApplicationContext context = startApplication()) {
            return context.getBean(DbStateMachineConfig.class)
                    .getStateLogStore()
                    .getStateMachineInstance(instanceId);
        }
    }

    private GenericApplicationContext startApplication() {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean(DbStateMachineConfig.class, () -> {
            DbStateMachineConfig config = new DbStateMachineConfig();
            config.setDataSource(database);
            config.setResources(new String[0]);

            // Use real execution logs without contacting a transaction coordinator.
            DbAndReportTcStateLogStore logs = new DbAndReportTcStateLogStore();
            logs.setDataSource(database);
            logs.setDbType("H2");
            logs.setTablePrefix(config.getTablePrefix());
            logs.setDefaultTenantId(config.getDefaultTenantId());
            logs.setSeqGenerator(config.getSeqGenerator());
            config.setStateLogStore(logs);
            return config;
        });
        context.registerBean(ProcessCtrlStateMachineEngine.class, () -> {
            ProcessCtrlStateMachineEngine engine = new ProcessCtrlStateMachineEngine();
            engine.setStateMachineConfig(context.getBean(DbStateMachineConfig.class));
            return engine;
        });
        context.refresh();
        return context;
    }

    private Saga<Order> registerOrder(SagaFactory factory, String version, List<String> calls, boolean failPayment) {
        return factory.create("order", Order.class)
                .version(version)
                .step("stock")
                .actionVoid(order -> calls.add("stock/" + version + "/" + order.getId()))
                .compensateVoid(order -> calls.add("restore/" + version + "/" + order.getId()))
                .step("pay")
                .actionVoid(order -> {
                    calls.add("pay/" + version + "/" + order.getId());
                    if (failPayment) {
                        throw new Order.PaymentUnavailable();
                    }
                })
                .retry(Order.PaymentUnavailable.class, 1)
                .compensateVoid(order -> calls.add("refund/" + version + "/" + order.getId()))
                .step("create")
                .actionVoid(order -> calls.add("create/" + version + "/" + order.getId()))
                .build();
    }
}
