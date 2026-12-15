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

import org.apache.seata.saga.engine.store.db.DbAndReportTcStateLogStore;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.sql.Timestamp;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateLogStoreRecoveryTest {

    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private DbAndReportTcStateLogStore store;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("saga/sql/h2_init.sql")
                .build();
        jdbc = new JdbcTemplate(database);
        store = new DbAndReportTcStateLogStore();
        store.setDataSource(database);
        store.setDbType("h2");
        store.setTablePrefix("seata_");
        store.setDefaultTenantId("tenant");
        jdbc.update("INSERT INTO seata_state_machine_inst"
                + " (id, machine_id, tenant_id, business_key, gmt_started, gmt_updated, status)"
                + " VALUES ('machine', 'definition', 'tenant', 'order', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'UN')");
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
    }

    @ParameterizedTest
    @CsvSource({
        ", 50, SU, second, first, SU",
        ", 50, FA, second, first, FA",
        "50, , RU, second, first, RU",
        ", , RU, second, first, RU",
        "40, 50, SU, second, first, SU",
        "50, 40, FA, first, second, SU",
        "40, 40, FA, first, second, SU"
    })
    void rebuildsRetryAndCompensationAttempts(
            Integer firstEnd,
            Integer secondEnd,
            String secondStatus,
            String effective,
            String superseded,
            ExecutionStatus expectedStatus) {
        String firstStatus = firstEnd == null ? "RU" : "SU";
        insertOriginalStates();
        insertAttempt("first", 10, firstEnd, firstStatus);
        insertAttempt("second", 20, secondEnd, secondStatus);
        assertBothLookups(effective, expectedStatus, superseded);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ABC", "ACB", "BAC", "BCA", "CAB", "CBA"})
    void unfinishedMiddleAttemptChangesWhichCompletedAttemptIsEffective(String insertionOrder) {
        insertOriginalStates();
        for (char attempt : insertionOrder.toCharArray()) {
            switch (attempt) {
                case 'A':
                    insertAttempt("A", 10, 50, "SU");
                    break;
                case 'B':
                    insertAttempt("B", 20, null, "RU");
                    break;
                case 'C':
                    insertAttempt("C", 30, 40, "FA");
                    break;
                default:
                    throw new AssertionError("Unknown attempt: " + attempt);
            }
        }
        assertBothLookups("C", ExecutionStatus.FA, "A", "B");

        assertEquals(2, jdbc.update("DELETE FROM seata_state_inst WHERE id IN ('undo-B', 'retry-B')"));
        assertBothLookups("A", ExecutionStatus.SU, "C");
    }

    @ParameterizedTest
    @CsvSource({", , B, A, RU", "40, 40, A, B, SU"})
    void ordersAttemptsWithEqualStartTimesById(
            Integer firstEnd, Integer secondEnd, String effective, String superseded, ExecutionStatus expectedStatus) {
        insertOriginalStates();
        insertAttempt("B", 10, secondEnd, secondEnd == null ? "RU" : "FA");
        insertAttempt("A", 10, firstEnd, firstEnd == null ? "RU" : "SU");
        assertBothLookups(effective, expectedStatus, superseded);
    }

    private void insertOriginalStates() {
        insertState("deduct", 1, 2, "SU", null, null);
        insertState("charge", 1, 2, "FA", null, null);
    }

    private void insertAttempt(String id, int started, Integer end, String status) {
        insertState("undo-" + id, started, end, status, "deduct", null);
        insertState("retry-" + id, started, end, status, null, "charge");
    }

    private void insertState(
            String id, int started, Integer end, String status, String compensatedFor, String retriedFor) {
        jdbc.update(
                "INSERT INTO seata_state_inst (id, machine_inst_id, name, type, gmt_started, gmt_end,"
                        + " status, state_id_compensated_for, state_id_retried_for)"
                        + " VALUES (?, 'machine', ?, 'ServiceTask', ?, ?, ?, ?, ?)",
                id,
                id,
                new Timestamp(started),
                end == null ? null : new Timestamp(end),
                status,
                compensatedFor,
                retriedFor);
    }

    private void assertBothLookups(String effective, ExecutionStatus expectedStatus, String... superseded) {
        assertAll(
                () -> assertRecoveredAttempts(
                        store.getStateMachineInstanceByBusinessKey("order", null),
                        effective,
                        expectedStatus,
                        superseded),
                () -> assertRecoveredAttempts(
                        store.getStateMachineInstance("machine"), effective, expectedStatus, superseded));
    }

    private void assertRecoveredAttempts(
            StateMachineInstance instance, String effective, ExecutionStatus expectedStatus, String... superseded) {
        Map<String, StateInstance> states = instance.getStateMap();
        StateInstance compensation = states.get("undo-" + effective);
        assertSame(compensation, states.get("deduct").getCompensationState());
        assertFalse(states.get("deduct").isIgnoreStatus());
        assertFalse(compensation.isIgnoreStatus());
        assertEquals(expectedStatus, states.get("deduct").getCompensationStatus());

        StateInstance retry = states.get("retry-" + effective);
        assertTrue(states.get("charge").isIgnoreStatus());
        assertFalse(retry.isIgnoreStatus());
        assertEquals(expectedStatus, retry.getStatus());
        for (String id : superseded) {
            assertTrue(states.get("undo-" + id).isIgnoreStatus());
            assertTrue(states.get("retry-" + id).isIgnoreStatus());
        }
    }
}
