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

import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.sqlparser.SQLType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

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

/**
 * Regression tests for JDBC savepoint rollback lifecycle in {@link ConnectionProxy} and {@link ConnectionContext}.
 */
class ConnectionProxySavepointRollbackTest {

    private static Connection openH2Connection() throws SQLException {
        String url = "jdbc:h2:mem:sp_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        Connection conn = DriverManager.getConnection(url, "sa", "");
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t_sp (id INT PRIMARY KEY, val VARCHAR(64))");
        }
        conn.setAutoCommit(false);
        return conn;
    }

    private static DataSourceProxy mockH2DataSourceProxy() {
        DataSourceProxy dataSourceProxy = mock(DataSourceProxy.class);
        when(dataSourceProxy.getResourceId()).thenReturn("jdbc:h2:mem:savepoint-test");
        when(dataSourceProxy.getDbType()).thenReturn("h2");
        return dataSourceProxy;
    }

    private static void insertRow(Connection conn, int id, String val) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t_sp (id, val) VALUES (?, ?)")) {
            ps.setInt(1, id);
            ps.setString(2, val);
            ps.executeUpdate();
        }
    }

    private static List<Integer> queryIds(Connection conn) throws SQLException {
        List<Integer> ids = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT id FROM t_sp ORDER BY id")) {
            while (rs.next()) {
                ids.add(rs.getInt(1));
            }
        }
        return ids;
    }

    private static Savepoint createSavepoint(Connection conn, boolean named, String name) throws SQLException {
        return named ? conn.setSavepoint(name) : conn.setSavepoint();
    }

    private static SQLUndoLog undoLog(String tableName) {
        SQLUndoLog log = new SQLUndoLog();
        log.setSqlType(SQLType.INSERT);
        log.setTableName(tableName);
        return log;
    }

    private static Set<String> lockKeySet(ConnectionContext context) {
        String keys = context.buildLockKeys();
        if (keys == null) {
            return Collections.emptySet();
        }
        return new HashSet<>(Arrays.asList(keys.split(";")));
    }

    @ParameterizedTest(name = "named={0}")
    @ValueSource(booleans = {false, true})
    void rawH2JdbcSupportsRepeatedRollbackNestedRollbackAndRelease(boolean named) throws SQLException {
        try (Connection conn = openH2Connection()) {
            insertRow(conn, 0, "before");
            Savepoint sp1 = createSavepoint(conn, named, "sp1");

            insertRow(conn, 1, "first");
            conn.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(conn));

            insertRow(conn, 2, "second");
            createSavepoint(conn, named, "sp2");
            insertRow(conn, 3, "nested");
            conn.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(conn));

            insertRow(conn, 4, "after_repeat");
            conn.releaseSavepoint(sp1);
            conn.commit();

            assertEquals(Arrays.asList(0, 4), queryIds(conn));
        }
    }

    @ParameterizedTest(name = "named={0}")
    @ValueSource(booleans = {false, true})
    void proxyRepeatedRollbackRetainsTargetAndAssociatesSubsequentWork(boolean named) throws SQLException {
        try (Connection raw = openH2Connection();
                ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), raw)) {
            ConnectionContext ctx = proxy.getContext();
            SQLUndoLog u0 = undoLog("t_0");
            SQLUndoLog u1 = undoLog("t_1");
            SQLUndoLog u2 = undoLog("t_2");
            SQLUndoLog u3 = undoLog("t_3");

            insertRow(raw, 0, "before");
            ctx.appendUndoItem(u0);
            ctx.appendLockKey("t_sp:0");

            Savepoint sp1 = createSavepoint(proxy, named, "sp1");

            insertRow(raw, 1, "first");
            ctx.appendUndoItem(u1);
            ctx.appendLockKey("t_sp:1");

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            // Subsequent work must still be associated with sp1 so a second rollback discards it.
            insertRow(raw, 2, "second");
            ctx.appendUndoItem(u2);
            ctx.appendLockKey("t_sp:2");

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            insertRow(raw, 3, "kept_after_sp1");
            ctx.appendUndoItem(u3);
            ctx.appendLockKey("t_sp:3");

            assertEquals(Arrays.asList(0, 3), queryIds(raw));
            assertEquals(Arrays.asList(u0, u3), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:3")), lockKeySet(ctx));
        }
    }

    @ParameterizedTest(name = "named={0}")
    @ValueSource(booleans = {false, true})
    void proxyReleaseAfterRollbackRetainsEarlierAndPostRollbackWork(boolean named) throws SQLException {
        try (Connection raw = openH2Connection();
                ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), raw)) {
            ConnectionContext ctx = proxy.getContext();
            SQLUndoLog u0 = undoLog("t_0");
            SQLUndoLog u1 = undoLog("t_1");
            SQLUndoLog u2 = undoLog("t_2");
            SQLUndoLog u3 = undoLog("t_3");

            insertRow(raw, 0, "before");
            ctx.appendUndoItem(u0);
            ctx.appendLockKey("t_sp:0");

            Savepoint sp1 = createSavepoint(proxy, named, "sp1");

            insertRow(raw, 1, "rolled_back");
            ctx.appendUndoItem(u1);
            ctx.appendLockKey("t_sp:1");

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            insertRow(raw, 2, "kept_via_release");
            ctx.appendUndoItem(u2);
            ctx.appendLockKey("t_sp:2");

            proxy.releaseSavepoint(sp1);
            assertEquals(Arrays.asList(0, 2), queryIds(raw));
            assertEquals(Arrays.asList(u0, u2), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:2")), lockKeySet(ctx));

            // Confirm u2 and t_sp:2 were moved to the enclosing context and survive a later savepoint rollback.
            Savepoint spAfter = createSavepoint(proxy, named, "sp_after");
            insertRow(raw, 3, "later_rolled_back");
            ctx.appendUndoItem(u3);
            ctx.appendLockKey("t_sp:3");
            proxy.rollback(spAfter);

            assertEquals(Arrays.asList(0, 2), queryIds(raw));
            assertEquals(Arrays.asList(u0, u2), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:2")), lockKeySet(ctx));
        }
    }

    @ParameterizedTest(name = "named={0}")
    @ValueSource(booleans = {false, true})
    void proxyRepeatedRollbackToEarlierNestedSavepointDiscardsLaterSavepoints(boolean named) throws SQLException {
        try (Connection raw = openH2Connection();
                ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), raw)) {
            ConnectionContext ctx = proxy.getContext();
            SQLUndoLog u0 = undoLog("t_0");
            SQLUndoLog u1 = undoLog("t_1");
            SQLUndoLog u2 = undoLog("t_2");
            SQLUndoLog u3 = undoLog("t_3");
            SQLUndoLog u4 = undoLog("t_4");
            SQLUndoLog u5 = undoLog("t_5");

            insertRow(raw, 0, "before");
            ctx.appendUndoItem(u0);
            ctx.appendLockKey("t_sp:0");

            Savepoint sp1 = createSavepoint(proxy, named, "sp1");
            insertRow(raw, 1, "at_sp1");
            ctx.appendUndoItem(u1);
            ctx.appendLockKey("t_sp:1");

            Savepoint sp2 = createSavepoint(proxy, named, "sp2");
            insertRow(raw, 2, "at_sp2");
            ctx.appendUndoItem(u2);
            ctx.appendLockKey("t_sp:2");

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            // sp2 is discarded from ConnectionContext when rolling back to sp1 (checked directly because
            // H2 1.4.181 does not reject rolling back to an invalidated nested savepoint).
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.removeSavepoint(sp2));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            insertRow(raw, 3, "retry_at_sp1");
            ctx.appendUndoItem(u3);
            ctx.appendLockKey("t_sp:3");

            Savepoint sp3 = createSavepoint(proxy, named, "sp3");
            insertRow(raw, 4, "retry_at_sp3");
            ctx.appendUndoItem(u4);
            ctx.appendLockKey("t_sp:4");

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            insertRow(raw, 5, "final_after_sp1");
            ctx.appendUndoItem(u5);
            ctx.appendLockKey("t_sp:5");

            proxy.releaseSavepoint(sp1);
            assertEquals(Arrays.asList(0, 5), queryIds(raw));
            assertEquals(Arrays.asList(u0, u5), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:5")), lockKeySet(ctx));
        }
    }

    @ParameterizedTest(name = "named={0}")
    @ValueSource(booleans = {false, true})
    void proxyInnerSavepointRollbackPreservesOuterSavepointAndBuffers(boolean named) throws SQLException {
        try (Connection raw = openH2Connection();
                ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), raw)) {
            ConnectionContext ctx = proxy.getContext();
            SQLUndoLog u0 = undoLog("t_0");
            SQLUndoLog u1 = undoLog("t_1");
            SQLUndoLog u2 = undoLog("t_2");
            SQLUndoLog u3 = undoLog("t_3");

            insertRow(raw, 0, "before");
            ctx.appendUndoItem(u0);
            ctx.appendLockKey("t_sp:0");

            Savepoint sp1 = createSavepoint(proxy, named, "sp1");
            insertRow(raw, 1, "at_sp1");
            ctx.appendUndoItem(u1);
            ctx.appendLockKey("t_sp:1");

            Savepoint sp2 = createSavepoint(proxy, named, "sp2");
            insertRow(raw, 2, "at_sp2");
            ctx.appendUndoItem(u2);
            ctx.appendLockKey("t_sp:2");

            proxy.rollback(sp2);
            assertEquals(Arrays.asList(0, 1), queryIds(raw));
            assertEquals(Arrays.asList(u0, u1), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:1")), lockKeySet(ctx));

            insertRow(raw, 3, "retry_at_sp2");
            ctx.appendUndoItem(u3);
            ctx.appendLockKey("t_sp:3");

            proxy.rollback(sp2);
            assertEquals(Arrays.asList(0, 1), queryIds(raw));
            assertEquals(Arrays.asList(u0, u1), ctx.getUndoItems());
            assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:1")), lockKeySet(ctx));

            proxy.rollback(sp1);
            assertEquals(Collections.singletonList(0), queryIds(raw));
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

            proxy.releaseSavepoint(sp1);
            assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));
        }
    }

    @Test
    void nullSavepointPerformsFullCleanup() throws SQLException {
        Connection target = mock(Connection.class);
        Savepoint sp1 = mock(Savepoint.class);
        Savepoint sp2 = mock(Savepoint.class);
        when(target.setSavepoint("sp1")).thenReturn(sp1);
        when(target.setSavepoint("sp2")).thenReturn(sp2);

        try (ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), target)) {
            ConnectionContext ctx = proxy.getContext();
            ctx.appendUndoItem(undoLog("t_0"));
            ctx.appendLockKey("t_sp:0");
            proxy.setSavepoint("sp1");
            ctx.appendUndoItem(undoLog("t_1"));
            ctx.appendLockKey("t_sp:1");
            proxy.setSavepoint("sp2");
            ctx.appendUndoItem(undoLog("t_2"));
            ctx.appendLockKey("t_sp:2");

            proxy.rollback(null);

            verify(target).rollback(null);
            assertFalse(ctx.hasUndoLog());
            assertFalse(ctx.hasLockKey());
            assertTrue(ctx.getUndoItems().isEmpty());
            assertNull(ctx.buildLockKeys());
            assertThrows(IndexOutOfBoundsException.class, () -> ctx.removeSavepoint(sp1));
        }
    }

    @Test
    void driverRollbackFailurePropagatesWithoutClearingContext() throws SQLException {
        Connection target = mock(Connection.class);
        Savepoint sp1 = mock(Savepoint.class);
        when(target.setSavepoint("sp1")).thenReturn(sp1);
        SQLException driverError = new SQLException("savepoint failure");
        doThrow(driverError).when(target).rollback(sp1);

        try (ConnectionProxy proxy = new ConnectionProxy(mockH2DataSourceProxy(), target)) {
            ConnectionContext ctx = proxy.getContext();
            SQLUndoLog u1 = undoLog("t_1");
            proxy.setSavepoint("sp1");
            ctx.appendUndoItem(u1);
            ctx.appendLockKey("t_sp:1");

            SQLException thrown = assertThrows(SQLException.class, () -> proxy.rollback(sp1));
            assertSame(driverError, thrown);
            assertEquals(Collections.singletonList(u1), ctx.getUndoItems());
            assertEquals(Collections.singleton("t_sp:1"), lockKeySet(ctx));
        }
    }

    @Test
    void unknownSavepointThrowsWithoutMutatingContext() {
        ConnectionContext ctx = new ConnectionContext();
        Savepoint sp1 = mock(Savepoint.class);
        Savepoint unknown = mock(Savepoint.class);
        SQLUndoLog u1 = undoLog("t_1");

        ctx.appendSavepoint(sp1);
        ctx.appendUndoItem(u1);
        ctx.appendLockKey("t_sp:1");

        assertThrows(IndexOutOfBoundsException.class, () -> ctx.removeSavepoint(unknown));
        assertEquals(Collections.singletonList(u1), ctx.getUndoItems());
        assertEquals(Collections.singleton("t_sp:1"), lockKeySet(ctx));
    }

    @Test
    void releaseSavepointMergesNestedWorkAndPreservesReleaseSemantics() {
        ConnectionContext ctx = new ConnectionContext();
        Savepoint sp1 = mock(Savepoint.class);
        Savepoint sp2 = mock(Savepoint.class);
        SQLUndoLog u0 = undoLog("t_0");
        SQLUndoLog u1 = undoLog("t_1");
        SQLUndoLog u2 = undoLog("t_2");

        ctx.appendUndoItem(u0);
        ctx.appendLockKey("t_sp:0");
        ctx.appendSavepoint(sp1);
        ctx.appendUndoItem(u1);
        ctx.appendLockKey("t_sp:1");
        ctx.appendSavepoint(sp2);
        ctx.appendUndoItem(u2);
        ctx.appendLockKey("t_sp:2");

        ctx.releaseSavepoint(sp2);
        assertEquals(Arrays.asList(u0, u1, u2), ctx.getUndoItems());
        assertEquals(new HashSet<>(Arrays.asList("t_sp:0", "t_sp:1", "t_sp:2")), lockKeySet(ctx));

        // u2 was merged into sp1, so rolling back to sp1 discards both u1 and u2 while keeping u0.
        ctx.removeSavepoint(sp1);
        assertEquals(Collections.singletonList(u0), ctx.getUndoItems());
        assertEquals(Collections.singleton("t_sp:0"), lockKeySet(ctx));

        // Releasing sp1 removes it from active savepoints; a subsequent release of sp1 fails as before.
        ctx.releaseSavepoint(sp1);
        assertThrows(IndexOutOfBoundsException.class, () -> ctx.releaseSavepoint(sp1));
    }
}
