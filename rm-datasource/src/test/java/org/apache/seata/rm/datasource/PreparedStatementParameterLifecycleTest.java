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
package org.apache.seata.rm.datasource;

import org.apache.seata.core.context.RootContext;
import org.junit.jupiter.api.Test;

import java.sql.BatchUpdateException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PreparedStatementParameterLifecycleTest {

    private static final String SQL = "UPDATE accounts SET amount = ? WHERE id = ?";

    @Test
    void repeatedExecutionKeepsOnlyCurrentBindings() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        proxy.setInt(1, 10);
        proxy.setInt(2, 1);
        proxy.executeUpdate();
        proxy.setInt(2, 2);
        assertEquals(Collections.singletonList(10), proxy.getParamsByIndex(1));
        assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
        proxy.executeUpdate();
        proxy.execute();
        assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
    }

    @Test
    void batchCopiesEveryBindingAndKeepsCurrentBindingsSeparate() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        proxy.setInt(1, 10);
        proxy.setInt(2, 1);
        proxy.addBatch();
        proxy.setInt(2, 2);
        proxy.addBatch();
        proxy.addBatch();
        proxy.clearParameters();
        proxy.setInt(1, 20);
        proxy.setInt(2, 3);
        when(raw.executeUpdate()).thenAnswer(call -> {
            assertEquals(Collections.singletonList(20), proxy.getParamsByIndex(1));
            assertEquals(Collections.singletonList(3), proxy.getParamsByIndex(2));
            return 1;
        });
        assertEquals(1, proxy.executeUpdate());
        doAnswer(call -> {
                    assertEquals(Arrays.asList(10, 10, 10), proxy.getParamsByIndex(1));
                    assertEquals(Arrays.asList(1, 2, 2), proxy.getParamsByIndex(2));
                    return new int[] {1, 1, 1};
                })
                .when(raw)
                .executeBatch();
        assertArrayEquals(new int[] {1, 1, 1}, proxy.executeBatch());
        assertEquals(Collections.singletonList(20), proxy.getParamsByIndex(1));
        assertEquals(Collections.singletonList(3), proxy.getParamsByIndex(2));
        proxy.addBatch();
        doAnswer(call -> {
                    assertEquals(Collections.singletonList(20), proxy.getParamsByIndex(1));
                    assertEquals(Collections.singletonList(3), proxy.getParamsByIndex(2));
                    return new int[] {1};
                })
                .when(raw)
                .executeBatch();
        assertArrayEquals(new int[] {1}, proxy.executeBatch());
    }

    @Test
    void clearBatchDoesNotClearCurrentBindings() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        proxy.setInt(1, 10);
        proxy.setInt(2, 1);
        proxy.addBatch();
        proxy.setInt(2, 2);
        proxy.clearBatch();
        assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
        proxy.addBatch();
        doAnswer(call -> {
                    assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
                    return new int[] {1};
                })
                .when(raw)
                .executeBatch();
        assertArrayEquals(new int[] {1}, proxy.executeBatch());
    }

    @Test
    void rejectsStringBatchWithoutChangingQueuedPreparedStatements() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        String invalidSql = "UPDATE accounts SET amount = 99 WHERE id = 3";
        RootContext.bind("batch-regression");
        try {
            assertThrows(SQLException.class, () -> proxy.addBatch(invalidSql));
            verify(raw, never()).addBatch(invalidSql);
            assertEquals(SQL, proxy.getTargetSQL());
        } finally {
            RootContext.unbind();
        }

        proxy.setInt(1, 10);
        proxy.setInt(2, 1);
        proxy.addBatch();
        assertThrows(SQLException.class, () -> proxy.addBatch(invalidSql));
        verify(raw, never()).addBatch(invalidSql);
        assertEquals(SQL, proxy.getTargetSQL());
        when(raw.executeBatch()).thenReturn(new int[] {1}, new int[0]);
        assertArrayEquals(new int[] {1}, proxy.executeBatch());
        assertArrayEquals(new int[0], proxy.executeBatch());
    }

    @Test
    void failedSetterPreservesLastAcceptedBinding() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        proxy.setInt(1, 10);
        doThrow(new SQLException("rejected")).when(raw).setInt(1, 99);
        assertThrows(SQLException.class, () -> proxy.setInt(1, 99));
        assertEquals(Collections.singletonList(10), proxy.getParamsByIndex(1));
    }

    @Test
    void dispatchedBatchFailureRestoresCurrentBindingsAndConsumesQueue() throws SQLException {
        PreparedStatement raw = mock(PreparedStatement.class);
        PreparedStatementProxy proxy = new PreparedStatementProxy(null, raw, SQL);
        proxy.setInt(1, 10);
        proxy.setInt(2, 1);
        proxy.addBatch();
        proxy.setInt(2, 2);
        when(raw.executeBatch()).thenThrow(new BatchUpdateException());
        assertThrows(BatchUpdateException.class, proxy::executeBatch);
        assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
        proxy.addBatch();
        doAnswer(call -> {
                    assertEquals(Collections.singletonList(2), proxy.getParamsByIndex(2));
                    return new int[] {1};
                })
                .when(raw)
                .executeBatch();
        assertArrayEquals(new int[] {1}, proxy.executeBatch());
    }
}
