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
        "40, , RU, second, first, RU",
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
        insertState("deduct", 1, 2, "SU", null, null);
        insertState("undo-first", 10, firstEnd, firstStatus, "deduct", null);
        insertState("undo-second", 20, secondEnd, secondStatus, "deduct", null);
        insertState("charge", 1, 2, "FA", null, null);
        insertState("retry-first", 10, firstEnd, firstStatus, null, "charge");
        insertState("retry-second", 20, secondEnd, secondStatus, null, "charge");

        assertAll(
                () -> assertRecoveredAttempts(
                        store.getStateMachineInstanceByBusinessKey("order", null),
                        effective,
                        superseded,
                        expectedStatus),
                () -> assertRecoveredAttempts(
                        store.getStateMachineInstance("machine"), effective, superseded, expectedStatus));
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

    private void assertRecoveredAttempts(
            StateMachineInstance instance, String effective, String superseded, ExecutionStatus expectedStatus) {
        Map<String, StateInstance> states = instance.getStateMap();
        StateInstance compensation = states.get("undo-" + effective);
        assertSame(compensation, states.get("deduct").getCompensationState());
        assertFalse(states.get("deduct").isIgnoreStatus());
        assertFalse(compensation.isIgnoreStatus());
        assertEquals(expectedStatus, states.get("deduct").getCompensationStatus());
        assertTrue(states.get("undo-" + superseded).isIgnoreStatus());

        StateInstance retry = states.get("retry-" + effective);
        assertTrue(states.get("charge").isIgnoreStatus());
        assertTrue(states.get("retry-" + superseded).isIgnoreStatus());
        assertFalse(retry.isIgnoreStatus());
        assertEquals(expectedStatus, retry.getStatus());
    }
}
