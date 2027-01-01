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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PreparedStatementBatchBindingsTest {

    private final PreparedStatement target = mock(PreparedStatement.class);
    private PreparedStatementProxy proxy;

    @BeforeEach
    void setUp() throws SQLException {
        proxy = new PreparedStatementProxy(mock(ConnectionProxy.class), target, "INSERT INTO yy VALUES (?, ?)");
    }

    @Test
    void rebindOnlyReplacesTheCurrentValueAndType() throws SQLException {
        proxy.setInt(1, 2024);
        proxy.setInt(2, 10);
        proxy.setObject(1, "0", Types.INTEGER);
        assertEquals(Collections.singletonList("0"), proxy.getParamsByIndex(1));
        assertTrue(proxy.hasTargetSqlTypes());
        assertEquals(Types.INTEGER, proxy.getTargetSqlType(1, 0));
        assertNull(proxy.getScaleOrLength(1, 0));
        assertNull(proxy.getTargetSqlType(1, 1));
        proxy.executeUpdate();

        proxy.setString(1, "00");
        proxy.executeUpdate();
        assertEquals(Collections.singletonList("00"), proxy.getParameters().get(1));
        assertEquals(Collections.singletonList(10), proxy.getParameters().get(2));
        assertFalse(proxy.hasTargetSqlTypes());
        assertNull(proxy.getTargetSqlType(1, 0));
        assertNull(proxy.getScaleOrLength(1, 0));
    }

    @Test
    void failedRebindKeepsTheLastSuccessfulValueTypeAndScale() throws SQLException {
        proxy.setObject(1, "12.34", Types.DECIMAL, 2);
        proxy.setInt(2, 10);
        doThrow(new SQLException("conversion")).when(target).setInt(1, 2024);
        assertThrows(SQLException.class, () -> proxy.setInt(1, 2024));
        assertEquals(Collections.singletonList("12.34"), proxy.getParamsByIndex(1));
        assertEquals(Types.DECIMAL, proxy.getTargetSqlType(1, 0));
        assertEquals(2, proxy.getScaleOrLength(1, 0));

        proxy.setObject(1, "0", Types.INTEGER);
        assertNull(proxy.getScaleOrLength(1, 0));
    }

    @Test
    void addBatchSnapshotsAllBindingsAndKeepsQueuedRowsSeparateFromSingleExecutions() throws SQLException {
        proxy.setString(1, "0");
        proxy.setInt(2, 10);
        proxy.addBatch();
        proxy.setInt(1, 2024);
        proxy.setObject(1, "0", Types.INTEGER, 0);
        proxy.addBatch();
        proxy.setInt(2, 30);
        proxy.addBatch();

        proxy.clearParameters();
        assertFalse(proxy.hasTargetSqlTypes());
        assertTrue(proxy.getParameters().isEmpty());
        proxy.setInt(1, 2025);
        proxy.setInt(2, 40);
        when(target.executeUpdate()).thenAnswer(call -> {
            assertEquals(Collections.singletonList(2025), proxy.getParameters().get(1));
            assertFalse(proxy.hasTargetSqlTypes());
            return 1;
        });
        proxy.executeUpdate();

        when(target.executeBatch()).thenAnswer(call -> {
            assertEquals(Arrays.asList("0", "0", "0"), proxy.getParameters().get(1));
            assertEquals(Arrays.asList(10, 10, 30), proxy.getParamsByIndex(2));
            assertTrue(proxy.hasTargetSqlTypes());
            assertNull(proxy.getTargetSqlType(1, 0));
            assertEquals(Types.INTEGER, proxy.getTargetSqlType(1, 1));
            assertEquals(Types.INTEGER, proxy.getTargetSqlType(1, 2));
            assertNull(proxy.getScaleOrLength(1, 0));
            assertEquals(0, proxy.getScaleOrLength(1, 1));
            assertEquals(0, proxy.getScaleOrLength(1, 2));
            return new int[] {1, 1, 1};
        });
        proxy.executeBatch();
        proxy.executeUpdate();
    }

    @Test
    void clearBatchRetainsBindingsButDropsPreviouslyQueuedRows() throws SQLException {
        proxy.setObject(1, "0", Types.DECIMAL, 2);
        proxy.setInt(2, 30);
        proxy.addBatch();
        proxy.clearBatch();
        assertEquals(Types.DECIMAL, proxy.getTargetSqlType(1, 0));
        when(target.executeBatch()).thenAnswer(call -> {
            assertTrue(proxy.getParameters().isEmpty());
            assertFalse(proxy.hasTargetSqlTypes());
            return new int[0];
        });
        proxy.executeBatch();
        when(target.execute()).thenAnswer(call -> {
            assertEquals(Collections.singletonList("0"), proxy.getParameters().get(1));
            assertEquals(2, proxy.getScaleOrLength(1, 0));
            return false;
        });
        assertFalse(proxy.execute());
    }

    @Test
    void failedClearOperationsKeepBothCurrentAndQueuedBindings() throws SQLException {
        proxy.setObject(1, "0", Types.INTEGER, 0);
        proxy.setInt(2, 10);
        proxy.addBatch();
        proxy.setObject(1, "12.34", Types.DECIMAL, 2);
        doThrow(new SQLException("batch")).when(target).clearBatch();
        doThrow(new SQLException("parameters")).when(target).clearParameters();
        assertThrows(SQLException.class, proxy::clearBatch);
        assertThrows(SQLException.class, proxy::clearParameters);
        when(target.executeBatch()).thenAnswer(call -> {
            assertEquals(0, proxy.getScaleOrLength(1, 0));
            assertEquals(Collections.singletonList("0"), proxy.getParameters().get(1));
            return new int[] {1};
        });
        proxy.executeBatch();
        assertEquals(2, proxy.getScaleOrLength(1, 0));
        assertEquals(Collections.singletonList("12.34"), proxy.getParameters().get(1));
    }

    @Test
    void failedExecutionClearsTheDriverBatch() throws SQLException {
        SQLException failure = new SQLException("execution");
        when(target.executeBatch()).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, proxy::executeBatch));
        verify(target).clearBatch();
    }

    @Test
    void failedBatchRestoresCurrentBindingsAndDoesNotReplayOldRows() throws SQLException {
        proxy.setInt(1, 2024);
        proxy.setInt(2, 10);
        proxy.addBatch();
        SQLException failure = new SQLException("execution");
        SQLException cleanup = new SQLException("cleanup");
        doThrow(cleanup).when(target).clearBatch();
        when(target.executeBatch()).thenThrow(failure).thenAnswer(call -> {
            assertEquals(Collections.singletonList(2025), proxy.getParameters().get(1));
            return new int[] {1};
        });
        assertSame(failure, assertThrows(SQLException.class, proxy::executeBatch));
        assertSame(cleanup, failure.getSuppressed()[0]);
        assertEquals(Collections.singletonList(2024), proxy.getParamsByIndex(1));

        proxy.setInt(1, 2025);
        proxy.addBatch();
        proxy.executeBatch();
    }
}
