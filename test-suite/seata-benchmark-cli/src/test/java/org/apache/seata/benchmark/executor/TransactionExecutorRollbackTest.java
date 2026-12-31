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
package org.apache.seata.benchmark.executor;

import org.apache.seata.benchmark.config.BenchmarkConfig;
import org.apache.seata.benchmark.constant.BenchmarkConstants;
import org.apache.seata.benchmark.model.BenchmarkMetrics;
import org.apache.seata.benchmark.model.TransactionRecord;
import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.exception.TransactionException;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.model.TransactionManager;
import org.apache.seata.tm.TransactionManagerHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionExecutorRollbackTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(TransactionExecutorRollbackTest.class);

    private TransactionManager previousTm;
    private StubTransactionManager stubTm;

    @BeforeEach
    void setUp() {
        RootContext.unbind();
        try {
            previousTm = TransactionManagerHolder.get();
        } catch (ShouldNeverHappenException ignored) {
            previousTm = null;
        }
        stubTm = new StubTransactionManager();
        TransactionManagerHolder.set(stubTm);
    }

    @AfterEach
    void tearDown() {
        RootContext.unbind();
        TransactionManagerHolder.set(previousTm);
    }

    @Test
    void atModeSimulatedRollbackCompletedIsNotCountedAsExecutionFailed() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setBranches(0);
        config.setRollbackPercentage(100);
        stubTm.rollbackStatus = GlobalStatus.Rollbacked;

        ATModeExecutor executor = new ATModeExecutor(config);
        TransactionRecord record = executor.execute();

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(record.getStatus(), record.getDuration());

        assertEquals(BenchmarkConstants.STATUS_ROLLBACKED, record.getStatus());
        assertFalse(record.isSuccess());
        assertEquals(1, stubTm.rollbackCalls.get());
        assertEquals(0, stubTm.commitCalls.get());
        assertEquals(0, metrics.getExecutionFailedCount());
    }

    @Test
    void realBusinessFailureIsStillCountedAsExecutionFailed() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setBranches(0);
        config.setRollbackPercentage(0);
        stubTm.rollbackStatus = GlobalStatus.Rollbacked;

        AbstractTransactionExecutor executor = new AbstractTransactionExecutor(config) {
            @Override
            public void init() {}

            @Override
            protected String getTransactionName() {
                return "test-real-failure";
            }

            @Override
            protected int getBranchCount() {
                return 0;
            }

            @Override
            protected void executeBusinessLogic() {
                throw new RuntimeException("boom");
            }

            @Override
            protected Logger getLogger() {
                return LOGGER;
            }

            @Override
            public void destroy() {}
        };

        TransactionRecord record = executor.execute();

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(record.getStatus(), record.getDuration());

        assertEquals(BenchmarkConstants.STATUS_FAILED, record.getStatus());
        assertFalse(record.isSuccess());
        assertTrue(stubTm.rollbackCalls.get() >= 1);
        assertEquals(1, metrics.getExecutionFailedCount());
    }

    @Test
    void simulatedRollbackWithTransactionExceptionIsCountedAsExecutionFailed() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setBranches(0);
        config.setRollbackPercentage(100);
        stubTm.rollbackException = new TransactionException("rollback rpc failed");

        TransactionRecord record = new ATModeExecutor(config).execute();

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(record.getStatus(), record.getDuration());

        assertEquals(BenchmarkConstants.STATUS_FAILED, record.getStatus());
        assertFalse(record.isSuccess());
        assertTrue(stubTm.rollbackCalls.get() >= 1);
        assertEquals(1, metrics.getExecutionFailedCount());
    }

    @Test
    void simulatedRollbackRetryingIsCountedAsExecutionFailed() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setBranches(0);
        config.setRollbackPercentage(100);
        stubTm.rollbackStatus = GlobalStatus.RollbackRetrying;

        TransactionRecord record = new ATModeExecutor(config).execute();

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(record.getStatus(), record.getDuration());

        assertEquals(BenchmarkConstants.STATUS_FAILED, record.getStatus());
        assertFalse(record.isSuccess());
        assertTrue(stubTm.rollbackCalls.get() >= 1);
        assertEquals(1, metrics.getExecutionFailedCount());
    }

    @Test
    void commitSuccessIsCountedAsCommitted() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setBranches(0);
        config.setRollbackPercentage(0);
        stubTm.commitStatus = GlobalStatus.Committed;

        TransactionRecord record = new ATModeExecutor(config).execute();

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(record.getStatus(), record.getDuration());

        assertEquals(BenchmarkConstants.STATUS_COMMITTED, record.getStatus());
        assertTrue(record.isSuccess());
        assertEquals(1, stubTm.commitCalls.get());
        assertEquals(0, stubTm.rollbackCalls.get());
        assertEquals(1, metrics.getSuccessCount());
        assertEquals(0, metrics.getExecutionFailedCount());
    }

    @Test
    void resetClearsRollbackedAndExecutionFailedCounts() {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(BenchmarkConstants.STATUS_ROLLBACKED, 10L);
        metrics.recordTransaction(BenchmarkConstants.STATUS_FAILED, 20L);
        metrics.recordFailure(30L);

        assertEquals(3, metrics.getTotalCount());
        assertEquals(3, metrics.getFailedCount());
        assertEquals(2, metrics.getExecutionFailedCount());

        metrics.reset();

        assertEquals(0, metrics.getTotalCount());
        assertEquals(0, metrics.getFailedCount());
        assertEquals(0, metrics.getExecutionFailedCount());

        // Subsequent failed transaction should not underflow or drift after reset.
        metrics.recordTransaction(BenchmarkConstants.STATUS_FAILED, 5L);
        assertEquals(1, metrics.getExecutionFailedCount());
    }

    private static class StubTransactionManager implements TransactionManager {
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger rollbackCalls = new AtomicInteger();
        GlobalStatus commitStatus = GlobalStatus.Committed;
        GlobalStatus rollbackStatus = GlobalStatus.Rollbacked;
        TransactionException rollbackException;

        @Override
        public String begin(String applicationId, String transactionServiceGroup, String name, int timeout) {
            return "127.0.0.1:8091:1";
        }

        @Override
        public GlobalStatus commit(String xid) {
            commitCalls.incrementAndGet();
            return commitStatus;
        }

        @Override
        public GlobalStatus rollback(String xid) throws TransactionException {
            rollbackCalls.incrementAndGet();
            if (rollbackException != null) {
                throw rollbackException;
            }
            return rollbackStatus;
        }

        @Override
        public GlobalStatus getStatus(String xid) {
            return rollbackStatus;
        }

        @Override
        public GlobalStatus globalReport(String xid, GlobalStatus globalStatus) {
            return globalStatus;
        }
    }
}
