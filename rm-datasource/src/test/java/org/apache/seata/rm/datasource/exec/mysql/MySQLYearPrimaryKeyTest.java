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
package org.apache.seata.rm.datasource.exec.mysql;

import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.PreparedStatementProxy;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Types;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySQLYearPrimaryKeyTest {

    @Test
    void mapsYearBoundariesAndRejectsAmbiguousInputs() {
        assertThat(MySQLInsertExecutor.normalizeYear(0, null)).isZero();
        assertThat(MySQLInsertExecutor.normalizeYear("0", Types.VARCHAR)).isEqualTo(2000);
        assertThat(MySQLInsertExecutor.normalizeYear("00", null)).isEqualTo(2000);
        assertThat(MySQLInsertExecutor.normalizeYear("0000", null)).isZero();
        assertThat(MySQLInsertExecutor.normalizeYear(1, null)).isEqualTo(2001);
        assertThat(MySQLInsertExecutor.normalizeYear("69", null)).isEqualTo(2069);
        assertThat(MySQLInsertExecutor.normalizeYear(70, null)).isEqualTo(1970);
        assertThat(MySQLInsertExecutor.normalizeYear(99, null)).isEqualTo(1999);
        assertThat(MySQLInsertExecutor.normalizeYear(1901, null)).isEqualTo(1901);
        assertThat(MySQLInsertExecutor.normalizeYear("2155", null)).isEqualTo(2155);
        for (Object invalid : new Object[] {null, "0 ", "1.5", -1, 100, 1900, 2156, 65536}) {
            assertThrows(NotSupportYetException.class, () -> MySQLInsertExecutor.normalizeYear(invalid, null));
        }
        assertThrows(NotSupportYetException.class, () -> MySQLInsertExecutor.normalizeYear(0, Types.VARCHAR));
        assertThrows(NotSupportYetException.class, () -> MySQLInsertExecutor.normalizeYear("0", Types.DATE));
    }

    @Test
    void looksUpStoredKeysAndRefusesPartialOrUnrelatedImages() throws Throwable {
        // Model the stored YEAR values numerically so these lookups run without a MySQL server.
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL;DATABASE_TO_UPPER=false");
                Statement statement = db.createStatement();
                MockedStatic<TableMetaCacheFactory> caches = mockStatic(TableMetaCacheFactory.class)) {
            statement.execute("CREATE TABLE yy (yr SMALLINT PRIMARY KEY)");
            db.setAutoCommit(false);
            DataSourceProxy source = mock(DataSourceProxy.class);
            when(source.getDbType()).thenReturn("mysql");
            ConnectionProxy proxy = new ConnectionProxy(source, db);
            TableMetaCache cache = mock(TableMetaCache.class);
            caches.when(() -> TableMetaCacheFactory.getTableMetaCache("mysql")).thenReturn(cache);
            when(cache.getTableMeta(db, "yy", null)).thenReturn(yearTable());

            String sql = "INSERT INTO yy (yr) VALUES (?), (?), (24), (2025)";
            try (PreparedStatement target = db.prepareStatement(sql)) {
                PreparedStatementProxy ps = new PreparedStatementProxy(proxy, target, sql);
                ps.setObject(1, "0", Types.INTEGER);
                ps.clearParameters();
                ps.setString(1, "0");
                ps.setObject(2, "0", Types.SMALLINT, 0);
                MySQLInsertExecutor executor = new MySQLInsertExecutor(
                        ps,
                        (s, args) -> statement.executeUpdate("INSERT INTO yy VALUES (0),(2000),(2024),(2025)"),
                        SQLVisitorFactory.get(sql, "mysql").get(0));
                executor.doExecute();
                String locks = proxy.getContext().buildLockKeys();
                assertThat(locks).startsWith("yy:");
                assertThat(locks.substring("yy:".length()).split(","))
                        .containsExactlyInAnyOrder("0", "2000", "2024", "2025");
                assertThat(proxy.getContext().getUndoItems()).hasSize(1);
                assertThat(executor.getPkValues().get("yr")).containsExactly(2000, 0, 2024, 2025);
            }

            proxy.getContext().reset();
            assertRejected(proxy, "(24),(2026)", 2); // Missing the second row
            assertRejected(proxy, "(24),(2025)", 1); // One row was already present
            assertRejected(proxy, "(24),(2025)", new int[] {1, Statement.SUCCESS_NO_INFO});
        }
    }

    private void assertRejected(ConnectionProxy proxy, String values, Object result) throws SQLException {
        String sql = "INSERT INTO yy (yr) VALUES " + values;
        try (StatementProxy<?> statement = (StatementProxy<?>) proxy.createStatement()) {
            MySQLInsertExecutor executor = new MySQLInsertExecutor(
                    statement,
                    (s, args) -> result,
                    SQLVisitorFactory.get(sql, "mysql").get(0));
            assertThrows(SQLException.class, executor::doExecute);
            assertThat(proxy.getContext().getUndoItems()).isEmpty();
            assertThat(proxy.getContext().hasLockKey()).isFalse();
        }
    }

    @Test
    void rollsBackTransactionIfSavepointIsLost() throws SQLException {
        ConnectionProxy connection = mock(ConnectionProxy.class);
        StatementProxy<?> statement = mock(StatementProxy.class);
        when(statement.getConnectionProxy()).thenReturn(connection);
        Savepoint savepoint = mock(Savepoint.class);
        when(connection.setSavepoint()).thenReturn(savepoint);
        SQLException lost = new SQLException("savepoint lost");
        doThrow(lost).when(connection).rollback(savepoint);
        MySQLInsertExecutor executor =
                new MySQLInsertExecutor(
                        statement,
                        (s, args) -> null,
                        SQLVisitorFactory.get("INSERT INTO yy VALUES (24)", "mysql")
                                .get(0)) {
                    @Override
                    protected TableMeta getTableMeta() {
                        return yearTable();
                    }
                };
        when(statement.getConnection()).thenThrow(new SQLException("image failure"));
        assertThat(executor.getYearKeys()).isNull();
        when(connection.getDbType()).thenReturn("mysql");
        SQLException failure = assertThrows(SQLException.class, executor::doExecute);
        assertThat(failure.getSuppressed()).containsExactly(lost);
        verify(connection).rollback();

        SQLException disconnected = new SQLException("transaction rollback failed");
        SQLException closeFailure = new SQLException("connection close failed");
        doThrow(disconnected).when(connection).rollback();
        doNothing().doThrow(closeFailure).when(connection).close();
        doThrow(new SQLException("second image failure"), new SQLException("third image failure"))
                .when(statement)
                .getConnection();
        SQLException secondFailure = assertThrows(SQLException.class, executor::doExecute);
        assertThat(secondFailure.getSuppressed()).containsExactly(lost, disconnected);
        SQLException thirdFailure = assertThrows(SQLException.class, executor::doExecute);
        assertThat(thirdFailure.getSuppressed()).containsExactly(lost, disconnected, closeFailure);
        verify(connection, times(2)).close();
    }

    @Test
    void comparesBinaryKeyComponentsByContent() {
        Field field = new Field();
        field.setValue(new byte[] {1, 2});
        Object first = MySQLInsertExecutor.fieldValues(Collections.singletonList(field));
        field.setValue(new byte[] {1, 2});
        assertThat(MySQLInsertExecutor.fieldValues(Collections.singletonList(field)))
                .isEqualTo(first);
        field.setValue(new byte[] {2, 1});
        assertThat(MySQLInsertExecutor.fieldValues(Collections.singletonList(field)))
                .isNotEqualTo(first);
    }

    static TableMeta yearTable() {
        ColumnMeta year = new ColumnMeta();
        year.setColumnName("yr");
        year.setDataType(Types.SMALLINT);
        year.setDataTypeName("YEAR");
        IndexMeta pk = new IndexMeta();
        pk.setIndextype(IndexType.PRIMARY);
        pk.setValues(Collections.singletonList(year));
        TableMeta table = new TableMeta();
        table.setTableName("yy");
        table.getAllColumns().put("yr", year);
        table.getAllIndexes().put("PRIMARY", pk);
        return table;
    }
}
