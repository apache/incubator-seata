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
import org.apache.seata.benchmark.model.TransactionRecord;
import org.apache.seata.common.exception.FrameworkException;
import org.apache.seata.core.exception.TransactionException;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.tm.api.GlobalTransaction;
import org.apache.seata.tm.api.GlobalTransactionContext;
import org.apache.seata.tm.api.GlobalTransactionRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.MockedStatic;

import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_BEGIN_FAILED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMMITTED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TransactionExecutorTest {

    @ParameterizedTest
    @EnumSource(
            value = BranchType.class,
            names = {"AT", "SAGA"})
    void recordsBeginFailureWithoutCompletingTransaction(BranchType mode) throws TransactionException {
        assertBeginFailure(mode, new TransactionException("begin failed"));
    }

    @ParameterizedTest
    @EnumSource(
            value = BranchType.class,
            names = {"AT", "SAGA"})
    void recordsConnectionFailureDuringBegin(BranchType mode) throws TransactionException {
        assertBeginFailure(mode, new FrameworkException("coordinator unavailable"));
    }

    private void assertBeginFailure(BranchType mode, Exception failure) throws TransactionException {
        GlobalTransaction tx = mock(GlobalTransaction.class);
        doThrow(failure).when(tx).begin(anyInt(), anyString());

        TransactionRecord result = execute(mode, tx);

        assertEquals(STATUS_BEGIN_FAILED, result.getStatus());
        assertNull(result.getXid());
        assertFalse(result.isSuccess());
        verify(tx, never()).getStatus();
        verify(tx, never()).commit();
        verify(tx, never()).rollback();
    }

    @ParameterizedTest
    @EnumSource(
            value = BranchType.class,
            names = {"AT", "SAGA"})
    void recordsCommitFailureAsFailureAfterBegin(BranchType mode) throws TransactionException {
        GlobalTransaction tx = mock(GlobalTransaction.class);
        when(tx.getXid()).thenReturn("benchmark-xid");
        when(tx.getStatus()).thenReturn(GlobalStatus.Begin);
        doThrow(new TransactionException("commit failed")).when(tx).commit();

        TransactionRecord result = execute(mode, tx);

        assertEquals(STATUS_FAILED, result.getStatus());
        assertEquals("benchmark-xid", result.getXid());
        assertFalse(result.isSuccess());
        verify(tx).commit();
    }

    @Test
    void recordsConnectionFailureDuringCommitAsFailureAfterBegin() throws TransactionException {
        GlobalTransaction tx = mock(GlobalTransaction.class);
        when(tx.getXid()).thenReturn("benchmark-xid");
        doThrow(new FrameworkException("coordinator unavailable")).when(tx).commit();

        TransactionRecord result = execute(BranchType.AT, tx);

        assertEquals(STATUS_FAILED, result.getStatus());
        assertEquals("benchmark-xid", result.getXid());
        assertFalse(result.isSuccess());
        verify(tx).commit();
    }

    @ParameterizedTest
    @EnumSource(
            value = BranchType.class,
            names = {"AT", "SAGA"})
    void recordsSuccessfulCommit(BranchType mode) throws TransactionException {
        GlobalTransaction tx = mock(GlobalTransaction.class);
        when(tx.getXid()).thenReturn("benchmark-xid");
        when(tx.getLocalStatus()).thenReturn(GlobalStatus.Committed);

        TransactionRecord result = execute(mode, tx);

        assertEquals(STATUS_COMMITTED, result.getStatus());
        assertEquals("benchmark-xid", result.getXid());
        assertTrue(result.isSuccess());
        verify(tx).commit();
    }

    private TransactionRecord execute(BranchType mode, GlobalTransaction tx) {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setRollbackPercentage(0);
        TransactionExecutor executor =
                mode == BranchType.AT ? new ATModeExecutor(config) : new SagaModeExecutor(config);

        when(tx.getGlobalTransactionRole()).thenReturn(GlobalTransactionRole.Launcher);
        when(tx.getCreateTime()).thenAnswer(invocation -> System.currentTimeMillis());
        try (MockedStatic<GlobalTransactionContext> context = mockStatic(GlobalTransactionContext.class)) {
            context.when(GlobalTransactionContext::getCurrentOrCreate).thenReturn(tx);
            context.when(GlobalTransactionContext::getCurrent).thenReturn(null, tx);
            return executor.execute();
        }
    }
}
