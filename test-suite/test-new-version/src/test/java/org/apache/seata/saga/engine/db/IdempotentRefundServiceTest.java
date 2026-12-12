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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdempotentRefundServiceTest {

    private EmbeddedDatabase database;
    private IdempotentRefundService service;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .build();
        service = new IdempotentRefundService(database);
        service.initialize();
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
    }

    @Test
    void lateRedeliveryAfterTwoPartialRefundsUsesTheOriginalReceipt() {
        assertTrue(service.refund("first", "payment-a", "alice", 10));
        assertTrue(service.refund("second", "payment-a", "alice", 20));

        IdempotentRefundService restarted = new IdempotentRefundService(database);
        assertTrue(restarted.refund("first", "payment-a", "alice", 10));
        assertEquals(30, restarted.balance("alice"));
        assertEquals(1, restarted.receiptCount("first"));
        assertEquals(1, restarted.receiptCount("second"));
    }

    @Test
    void concurrentDeliveriesAcknowledgeTheSameRefund() throws Exception {
        IdempotentRefundService other = new IdempotentRefundService(database);
        int deliveries = 8;
        CountDownLatch ready = new CountDownLatch(deliveries);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(deliveries);
        try {
            List<Future<Boolean>> acknowledgements = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                IdempotentRefundService recipient = (i % 2 == 0) ? service : other;
                acknowledgements.add(workers.submit(() -> deliver(recipient, ready, start)));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Boolean> acknowledgement : acknowledgements) {
                assertTrue(acknowledgement.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, service.receiptCount("refund"));
            assertEquals(10, service.balance("alice"));
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static boolean deliver(IdempotentRefundService participant, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        assertTrue(start.await(10, TimeUnit.SECONDS));
        return participant.refund("refund", "payment-a", "alice", 10);
    }

    @Test
    void failedCreditRollsBackTheReceiptSoTheSameRequestCanSucceed() {
        JdbcTemplate jdbc = new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE refund_credit ADD CONSTRAINT reject_credit CHECK (amount < 10)");
        assertThrows(DataIntegrityViolationException.class, () -> service.refund("refund", "payment-a", "alice", 10));
        assertEquals(0, service.receiptCount("refund"));
        assertEquals(0, service.balance("alice"));

        jdbc.execute("ALTER TABLE refund_credit DROP CONSTRAINT reject_credit");
        assertTrue(service.refund("refund", "payment-a", "alice", 10));
        assertEquals(1, service.receiptCount("refund"));
        assertEquals(10, service.balance("alice"));
    }

    @Test
    void participantCommitSurvivesCallerRollback() {
        TransactionTemplate caller = new TransactionTemplate(new DataSourceTransactionManager(database));
        caller.execute(status -> {
            assertTrue(service.refund("refund", "payment-a", "alice", 10));
            status.setRollbackOnly();
            return null;
        });

        assertEquals(1, service.receiptCount("refund"));
        assertEquals(10, service.balance("alice"));
        assertTrue(service.refund("refund", "payment-a", "alice", 10));
        assertEquals(10, service.balance("alice"));
    }

    @Test
    void redeliveryChecksTheCommittedReceiptEvenWhenTheCallerHasAnOlderSnapshot() {
        JdbcTemplate jdbc = new JdbcTemplate(database);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(database);
        TransactionTemplate caller = new TransactionTemplate(manager);
        caller.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        TransactionTemplate fresh = new TransactionTemplate(manager);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        caller.execute(status -> {
            assertEquals(0, service.receiptCount("refund"));
            assertTrue(service.refund("refund", "payment-a", "alice", 10));
            int committedCount = fresh.execute(read -> service.receiptCount("refund"));
            assertEquals(1, committedCount);

            // H2 1.4.181 maps REPEATABLE_READ to a lock mode that permits this phantom.
            int isolation = jdbc.execute((ConnectionCallback<Integer>) Connection::getTransactionIsolation);
            if (isolation == Connection.TRANSACTION_REPEATABLE_READ) {
                assertEquals(0, service.receiptCount("refund"));
            }
            assertTrue(service.refund("refund", "payment-a", "alice", 10));
            return null;
        });

        assertEquals(1, service.receiptCount("refund"));
        assertEquals(10, service.balance("alice"));
    }

    @Test
    void rejectsReusedKeysWithDifferentRefundParameters() {
        assertTrue(service.refund("refund", "payment-a", "alice", 10));
        assertThrows(IllegalArgumentException.class, () -> service.refund("refund", "payment-b", "alice", 10));
        assertThrows(IllegalArgumentException.class, () -> service.refund("refund", "payment-a", "alice", 20));
        assertThrows(IllegalArgumentException.class, () -> service.refund("refund", "payment-a", "bob", 10));
        assertEquals(1, service.receiptCount("refund"));
        assertEquals(10, service.balance("alice"));
        assertEquals(0, service.balance("bob"));
    }
}
