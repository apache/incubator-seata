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
package org.apache.seata.rm.datasource.exec;

import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.DefaultValues;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.core.exception.BranchTransactionException;
import org.apache.seata.core.exception.TransactionExceptionCode;
import org.apache.seata.rm.datasource.ConnectionContext;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.AbstractUndoExecutor;
import org.apache.seata.rm.datasource.undo.SQLUndoDirtyException;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.UndoLogConstants;
import org.apache.seata.rm.datasource.undo.mysql.MySQLUndoDeleteExecutor;
import org.apache.seata.rm.datasource.undo.mysql.MySQLUndoLogManager;
import org.apache.seata.rm.datasource.undo.mysql.MySQLUndoUpdateExecutor;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Executes the MySQL RM image and undo SQL against an isolated H2 database in MySQL mode. */
class MySQLNumericColumnImageTest {
    private Connection connection;
    private Statement statement;
    private ConnectionProxy connectionProxy;
    private StatementProxy<Statement> statementProxy;
    private TableMeta tableMeta;

    @BeforeEach
    void setUp() throws SQLException {
        connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        statement = connection.createStatement();
        statement.execute("CREATE SCHEMA shop");
        statement.execute("CREATE TABLE shop.sku (id INT PRIMARY KEY, `1E3` INT, `desc` INT)");
        statement.executeUpdate("INSERT INTO shop.sku VALUES (1, 42, 10), (2, 84, 20), (3, 126, 30)");
        connection.setAutoCommit(false);
        connectionProxy = mock(ConnectionProxy.class);
        when(connectionProxy.getDbType()).thenReturn(JdbcConstants.MYSQL);
        when(connectionProxy.getTargetConnection()).thenReturn(connection);
        statementProxy = new StatementProxy<>(connectionProxy, statement);
        tableMeta = new TableMeta();
        tableMeta.setTableName("shop.sku");
        for (String name : new String[] {"ID", "1E3", "DESC"}) {
            ColumnMeta column = new ColumnMeta();
            column.setColumnName(name);
            column.setDataType(Types.INTEGER);
            tableMeta.getAllColumns().put(name, column);
        }
        IndexMeta primary = new IndexMeta();
        primary.setIndextype(IndexType.PRIMARY);
        primary.setValues(Collections.singletonList(tableMeta.getColumnMeta("ID")));
        tableMeta.getAllIndexes().put("PRIMARY", primary);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1E3 AS `1E3`, id", "id, 1E3 AS `1E3`"})
    void legacyNumericProjectionRespectsDataValidation(String afterColumns) throws SQLException {
        // The old RM selected 1E3 without quotes. Give H2 the same JDBC label as MySQL.
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 1000 WHERE id = 1");
        TableRecords before = projection("1E3 AS `1E3`, id");
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 85 WHERE id = 2");
        TableRecords after = projection(afterColumns);
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            SQLException error = assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertTrue(error.getMessage().contains("1E3"));
            assertRows(1000, 85, 126);
        } else {
            undoUpdate(before, after);
            assertRows(1000, 1000, 126);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1E3", "ID+1"})
    void physicalColumnRollbackRespectsDataValidation(String name) throws SQLException {
        boolean numeric = "1E3".equals(name);
        if (!numeric) {
            addIntegerColumn(name);
        }
        String column = "`" + name + "`";
        int original = numeric ? 1000 : 42;
        statement.executeUpdate("UPDATE shop.sku SET " + column + " = " + original + " WHERE id <= 2");
        TableRecords before = projection("id, " + column);
        // Exercise both identical images and a genuine change to an expression-like column.
        int updated = numeric ? original : 11;
        statement.executeUpdate("UPDATE shop.sku SET " + column + " = " + updated + " WHERE id = 1");
        TableRecords after = projection(column + ", id");
        connection.commit();
        statement.executeUpdate("UPDATE shop.sku SET " + column + " = 77 WHERE id = 1");
        connection.commit();
        Connection target = mock(Connection.class, delegatesTo(connection));
        when(connectionProxy.getTargetConnection()).thenReturn(target);
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertEquals(values(77, original), imageValues(projection("id, " + column), name));
        } else {
            undoUpdate(before, after);
            verify(target, never()).prepareStatement(startsWith("SELECT"));
            assertEquals(values(original, original), imageValues(projection("id, " + column), name));
        }
    }

    @ParameterizedTest
    @CsvSource({"E-MAIL, true", "DISCOUNT%, true", "PRICE(USD), true", "A DIV B, true", "@X, true", "E-MAIL, false"})
    void persistedNoOpPreservesLaterWritesOnlyForKnownPhysicalImages(String name, boolean keepContext)
            throws Exception {
        addIntegerColumn(name);
        String update = "UPDATE shop.sku SET `" + name + "` = 42 WHERE id = 1";
        UpdateExecutor<Integer, Statement> executor = spy(new UpdateExecutor<>(
                statementProxy,
                null,
                SQLVisitorFactory.get(update, JdbcConstants.MYSQL).get(0)));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        statement.executeUpdate(update);
        SQLUndoLog log = executor.buildUndoItem(before, executor.afterImage(before));

        statement.execute("CREATE TABLE undo_log (branch_id BIGINT, xid VARCHAR, context VARCHAR(128),"
                + " rollback_info BLOB, log_status INT, log_created TIMESTAMP, log_modified TIMESTAMP)");
        DataSourceProxy source = mock(DataSourceProxy.class);
        when(source.getDbType()).thenReturn(JdbcConstants.MYSQL);
        when(source.getResourceId()).thenReturn("shop");
        when(source.getConnection()).thenReturn(connectionProxy);
        when(connectionProxy.getDataSourceProxy()).thenReturn(source);
        ConnectionContext context = mock(ConnectionContext.class);
        when(connectionProxy.getContext()).thenReturn(context);
        when(context.hasUndoLog()).thenReturn(true);
        when(context.getXid()).thenReturn("xid");
        when(context.getBranchId()).thenReturn(1L);
        when(context.getUndoItems()).thenReturn(Collections.singletonList(log));
        MySQLUndoLogManager manager = new MySQLUndoLogManager();
        manager.flushUndoLogs(connectionProxy);
        if (!keepContext) {
            // The same payload can come from an unquoted legacy expression.
            statement.executeUpdate(
                    "UPDATE undo_log SET context = 'serializer=" + UndoLogConstants.DEFAULT_SERIALIZER + "'");
        }
        connection.commit();
        statement.executeUpdate("UPDATE shop.sku SET `" + name + "` = 77 WHERE id = 1");
        connection.commit();

        boolean validate = AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE;
        boolean ambiguous = validate && !keepContext;
        Connection target = mock(Connection.class, delegatesTo(connection));
        when(connectionProxy.getTargetConnection()).thenReturn(target);
        try (MockedStatic<TableMetaCacheFactory> factory = mockStatic(TableMetaCacheFactory.class)) {
            TableMetaCache cache = mock(TableMetaCache.class);
            factory.when(() -> TableMetaCacheFactory.getTableMetaCache(JdbcConstants.MYSQL))
                    .thenReturn(cache);
            when(cache.getTableMeta(target, log.getTableName(), "shop")).thenReturn(tableMeta);
            if (ambiguous) {
                BranchTransactionException failure =
                        assertThrows(BranchTransactionException.class, () -> manager.undo(source, "xid", 1));
                assertEquals(TransactionExceptionCode.BranchRollbackFailed_Unretriable, failure.getCode());
            } else {
                manager.undo(source, "xid", 1);
                verify(target, never()).prepareStatement(startsWith("SELECT `"));
            }
        }
        assertEquals(values(validate ? 77 : 42, 42), imageValues(projection("id, `" + name + "`"), name));
        try (ResultSet logRows = statement.executeQuery("SELECT log_status FROM undo_log")) {
            assertEquals(ambiguous, logRows.next());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "A DIV B, 4",
        "A MOD B, 1",
        "@X, 123",
        "@1, 123",
        "@UNSET, CAST(NULL AS INTEGER)",
        "1E-325, CAST(0 AS DOUBLE)",
        "9007199254740993E0, CAST(9007199254740992 AS DOUBLE)",
        "0x12, X'12'",
        "0b101, X'05'",
        "-1, -1",
        ".1, 0.1",
        "1+2, 1+2",
        "~1, 18446744073709551614",
        "1E1+1, CAST(11 AS DOUBLE)",
        "ID+1, id+1"
    })
    void legacyExpressionProjectionRespectsDataValidation(String name, String expression) throws SQLException {
        addIntegerColumn(name);
        // Reproduce the label and value exposed by Connector/J for an unquoted projection.
        String projected = expression + " AS `" + name + "`";
        TableRecords before = projection(projected + ", id");
        statement.executeUpdate("UPDATE shop.sku SET `" + name + "` = 11 WHERE id = 2");
        TableRecords after = projection("id, " + projected);
        Collections.reverse(after.getRows());
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            SQLUndoDirtyException error = assertThrows(SQLUndoDirtyException.class, () -> undoUpdate(before, after));
            assertTrue(error.getMessage().contains(name), error.getMessage());
            assertEquals(values(42, 11), imageValues(projection("id, `" + name + "`"), name));
        } else {
            // Some of these expression values cannot fit in the H2 INT column.
            Connection target = mock(Connection.class);
            PreparedStatement update = mock(PreparedStatement.class);
            when(connectionProxy.getTargetConnection()).thenReturn(target);
            when(target.prepareStatement(startsWith("UPDATE"))).thenReturn(update);
            undoUpdate(before, after);
            verify(target, never()).prepareStatement(startsWith("SELECT"));
            verify(update, times(2)).executeUpdate();
        }
    }

    @Test
    void batchWithPhysicalValuesAndAnArithmeticAfterImage() throws SQLException {
        addIntegerColumn("1E1+1");
        statement.executeUpdate("UPDATE shop.sku SET `1E1+1` = 99 WHERE id = 2");
        TableRecords before = projection("`1E1+1`, id");
        statement.executeUpdate("UPDATE shop.sku SET `1E1+1` = 11 WHERE id = 1");
        statement.executeUpdate("UPDATE shop.sku SET `1E1+1` = 12 WHERE id = 2");
        TableRecords after = projection("id, CAST(11 AS DOUBLE) AS `1E1+1`");
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertEquals(values(11, 12), imageValues(projection("id, `1E1+1`"), "1E1+1"));
        } else {
            undoUpdate(before, after);
            assertEquals(values(42, 99), imageValues(projection("id, `1E1+1`"), "1E1+1"));
        }
    }

    @Test
    void changedExpressionRespectsDataValidation() throws SQLException {
        addIntegerColumn("ID+N");
        addIntegerColumn("N");
        TableRecords before = projection("id, n, id+n AS `ID+N`");
        statement.executeUpdate("UPDATE shop.sku SET n = 9, `ID+N` = 11 WHERE id <= 2");
        TableRecords after = projection("id+n AS `ID+N`, n, id");
        Collections.reverse(after.getRows());
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            assertThrows(SQLException.class, () -> undoUpdate(before, after));
            TableRecords current = projection("id, `ID+N`, n");
            assertEquals(values(11, 11), imageValues(current, "ID+N"));
            assertEquals(values(9, 9), imageValues(current, "N"));
        } else {
            undoUpdate(before, after);
            TableRecords current = projection("id, `ID+N`, n");
            assertEquals(values(43, 44), imageValues(current, "ID+N"));
            assertEquals(values(42, 42), imageValues(current, "N"));
        }
    }

    @Test
    void unchangedExpressionLikeColumnUsesThePhysicalValueForEachKey() throws SQLException {
        addIntegerColumn("ID+1");
        statement.executeUpdate("UPDATE shop.sku SET `ID+1` = 84 WHERE id = 2");
        TableRecords before = projection("id, `ID+1`, `desc`");
        statement.executeUpdate("UPDATE shop.sku SET `desc` = 11 WHERE id = 1");
        TableRecords after = projection("`ID+1`, `desc`, id");
        Collections.reverse(after.getRows());
        connection.commit();
        undoUpdate(before, after);
        assertRows(42, 84, 126);
        assertEquals(values(42, 84), imageValues(projection("id, `ID+1`"), "ID+1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1E-325", "9007199254740993E0", "0x12", "0b101", "-1", ".1", "1+2", "ID+1", "1ST"})
    void physicalExpressionLikeColumnCanBeRestored(String name) throws SQLException {
        addIntegerColumn(name);
        String column = "`" + name + "`";
        TableRecords before = projection(column + ", id");
        statement.executeUpdate("UPDATE shop.sku SET " + column + " = 11 WHERE id = 2");
        TableRecords after = projection("id, " + column);
        Collections.reverse(after.getRows());
        connection.commit();
        undoUpdate(before, after);
        assertEquals(values(42, 42), imageValues(projection("id, " + column), name));
    }

    private void addIntegerColumn(String name) throws SQLException {
        statement.execute("ALTER TABLE shop.sku ADD `" + name + "` INT DEFAULT 42");
        ColumnMeta column = new ColumnMeta();
        column.setColumnName(name);
        column.setDataType(Types.INTEGER);
        tableMeta.getAllColumns().put(name, column);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id, CAST(1E3 AS DOUBLE) AS `1E3`", "CAST(1E3 AS DOUBLE) AS `1E3`, id"})
    void batchWithPhysicalBeforeValueAndLiteralAfterValue(String afterColumns) throws SQLException {
        // Some older batch writers quote the before SELECT but not the after SELECT.
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 1000 WHERE id <= 2");
        TableRecords before = projection("`1E3`, id");
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 11 WHERE id = 1");
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 21 WHERE id = 2");
        TableRecords after = projection(afterColumns);
        connection.commit();
        assertEquals(1000, before.getRows().get(0).getFields().get(0).getValue());
        assertTrue(after.getRows().get(0).getFields().stream()
                .anyMatch(field -> Double.valueOf(1000).equals(field.getValue())));
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            // The after image is still wrong. Do not bypass normal validation.
            SQLException error = assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertEquals("SQLUndoDirtyException", error.getClass().getSimpleName());
            assertRows(11, 21, 126);
        } else {
            undoUpdate(before, after);
            assertRows(1000, 1000, 126);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"id, `1E3`", "id, CAST(1E3 AS DOUBLE) AS `1E3`"})
    void differentNumericRepresentationsRespectDataValidation(String afterColumns) throws SQLException {
        // A real value in the after image cannot recover a missing before value.
        TableRecords before = projection("CAST(1E3 AS DOUBLE) AS `1E3`, id");
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 1000 WHERE id <= 2");
        TableRecords after = projection(afterColumns);
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 77 WHERE id = 2");
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertRows(1000, 77, 126);
        } else {
            undoUpdate(before, after);
            assertRows(1000, 1000, 126);
        }
    }

    @Test
    void integerLiteralInTheAfterImageDoesNotInvalidateARealBeforeValue() throws SQLException {
        statement.execute("ALTER TABLE shop.sku ADD `000` SMALLINT DEFAULT 0");
        ColumnMeta column = new ColumnMeta();
        column.setColumnName("000");
        column.setDataType(Types.SMALLINT);
        tableMeta.getAllColumns().put("000", column);
        // Connector/J exposes SMALLINT as Integer, whereas H2 returns Short.
        String columns = "CAST(`000` AS INTEGER) AS `000`, id";
        TableRecords before = projection(columns);
        statement.executeUpdate("UPDATE shop.sku SET `000` = 11 WHERE id <= 2");
        TableRecords after = projection("id, CAST(0 AS BIGINT) AS `000`");
        connection.commit();
        if (AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            SQLException error = assertThrows(SQLException.class, () -> undoUpdate(before, after));
            assertEquals("SQLUndoDirtyException", error.getClass().getSimpleName());
        } else {
            undoUpdate(before, after);
        }
        int expected = AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE ? 11 : 0;
        assertEquals(values(expected, expected), imageValues(projection(columns), "000"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1000, 84})
    void unchangedNumericLiteralCanAccompanyARealUpdate(int second) throws SQLException {
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = 1000 WHERE id = 1");
        statement.executeUpdate("UPDATE shop.sku SET `1E3` = " + second + " WHERE id = 2");
        TableRecords before = projection("`1E3`, id, `desc`");
        statement.executeUpdate("UPDATE shop.sku SET `desc` = 11 WHERE id = 1");
        if (second == 84) {
            statement.executeUpdate("UPDATE shop.sku SET `1E3` = 85 WHERE id = 2");
        }
        TableRecords after = projection("id, `desc`, `1E3`");
        connection.commit();
        undoUpdate(before, after);
        assertRows(1000, second, 126);
    }

    private TableRecords projection(String columns) throws SQLException {
        try (ResultSet rows =
                statement.executeQuery("SELECT " + columns + " FROM shop.sku WHERE id <= 2 ORDER BY id")) {
            return TableRecords.buildRecords(tableMeta, rows);
        }
    }

    private void undoUpdate(TableRecords before, TableRecords after) throws SQLException {
        SQLUndoLog log = new SQLUndoLog();
        log.setSqlType(SQLType.UPDATE);
        log.setTableName("shop.sku");
        log.setBeforeImage(before);
        log.setAfterImage(after);
        new MySQLUndoUpdateExecutor(log).executeOn(connectionProxy);
    }

    @Test
    void testMultiUpdateImagesAndUndo() throws SQLException {
        String first = "UPDATE shop.sku SET `1E3` = 43, `desc` = 11 WHERE id = 1";
        String second = "UPDATE shop.sku SET `1E3` = 85, `desc` = 21 WHERE id = 2";
        List<SQLRecognizer> recognizers = SQLVisitorFactory.get(first + ";" + second, JdbcConstants.MYSQL);
        assertEquals(2, recognizers.size());
        MultiUpdateExecutor<Integer, Statement> executor =
                spy(new MultiUpdateExecutor<>(statementProxy, null, recognizers));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        assertEquals(values(42, 84), imageValues(before));
        assertEquals(values(10, 20), imageValues(before, "DESC"));
        assertEquals(1, statement.executeUpdate(first));
        assertEquals(1, statement.executeUpdate(second));
        TableRecords after = executor.afterImage(before);
        assertEquals(values(43, 85), imageValues(after));
        assertEquals(values(11, 21), imageValues(after, "DESC"));
        connection.commit();
        new MySQLUndoUpdateExecutor(executor.buildUndoItem(before, after)).executeOn(connectionProxy);
        connection.commit();
        assertRows(42, 84, 126);
    }

    @Test
    void testMultiUpdateChecksAutomaticColumnForDirtyData() throws SQLException {
        // H2 does not need to implement MySQL's ON UPDATE timestamp mechanism here: the
        // fixture explicitly changes the metadata-marked column as the database would.
        tableMeta.getColumnMeta("DESC").setOnUpdate(true);
        String first = "UPDATE shop.sku SET `1E3` = 43 WHERE id = 1";
        String second = "UPDATE shop.sku SET `1E3` = 85 WHERE id = 2";
        MultiUpdateExecutor<Integer, Statement> executor = spy(new MultiUpdateExecutor<>(
                statementProxy, null, SQLVisitorFactory.get(first + ";" + second, JdbcConstants.MYSQL)));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        assertEquals(values(10, 20), imageValues(before, "DESC"));
        statement.executeUpdate(first);
        statement.executeUpdate(second);
        statement.executeUpdate("UPDATE shop.sku SET `desc` = `desc` + 1 WHERE id IN (1, 2)");
        TableRecords after = executor.afterImage(before);
        assertEquals(values(11, 21), imageValues(after, "DESC"));
        connection.commit();
        statement.executeUpdate("UPDATE shop.sku SET `desc` = 99 WHERE id = 1");
        connection.commit();
        if (!AbstractUndoExecutor.IS_UNDO_DATA_VALIDATION_ENABLE) {
            undoUpdate(before, after);
            assertRows(42, 84, 126);
            return;
        }
        SQLException dirty = assertThrows(
                SQLException.class,
                () -> new MySQLUndoUpdateExecutor(executor.buildUndoItem(before, after)).executeOn(connectionProxy));
        assertEquals("SQLUndoDirtyException", dirty.getClass().getSimpleName());
        assertEquals("Has dirty records when undo.", dirty.getMessage());
        connection.rollback();
        try (ResultSet rows = statement.executeQuery("SELECT `1E3`, `desc` FROM shop.sku WHERE id = 1")) {
            assertTrue(rows.next());
            assertEquals(43, rows.getInt(1));
            assertEquals(99, rows.getInt(2));
        }
        statement.executeUpdate("UPDATE shop.sku SET `desc` = 11 WHERE id = 1");
        connection.commit();
        new MySQLUndoUpdateExecutor(executor.buildUndoItem(before, after)).executeOn(connectionProxy);
        connection.commit();
        assertRows(42, 84, 126);
    }

    @Test
    void multiUpdateAutomaticDateTimeRetainsTheJdbcNameForValidation() throws SQLException {
        statement.execute("ALTER TABLE shop.sku ADD a DATETIME DEFAULT '2022-02-02 01:02:03'");
        ColumnMeta date = new ColumnMeta();
        date.setColumnName("A");
        date.setOnUpdate(true);
        date.setDataType(Types.TIMESTAMP);
        date.setDataTypeName("DATETIME");
        tableMeta.getAllColumns().put("A", date);
        String update = "UPDATE shop.sku SET `1E3` = 43 WHERE id = 1;UPDATE shop.sku SET `1E3` = 85 WHERE id = 2";
        List<SQLRecognizer> batch = SQLVisitorFactory.get(update, JdbcConstants.MYSQL);
        MultiUpdateExecutor<Integer, Statement> executor = spy(new MultiUpdateExecutor<>(statementProxy, null, batch));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        statement.executeUpdate(update);
        statement.executeUpdate("UPDATE shop.sku SET a = '2023-11-14 22:13:20' WHERE id <= 2");
        TableRecords after = executor.afterImage(before);
        executor.prepareUndoLog(before, after);
        boolean onlyCare = ConfigurationFactory.getInstance()
                .getBoolean(
                        ConfigurationKeys.TRANSACTION_UNDO_ONLY_CARE_UPDATE_COLUMNS,
                        DefaultValues.DEFAULT_ONLY_CARE_UPDATE_COLUMNS);
        String beforeName = onlyCare && "fastjson".equalsIgnoreCase(UndoLogConstants.DEFAULT_SERIALIZER) ? "`A`" : "A";
        for (int i = 0; i < 2; i++) {
            assertTrue(before.getRows().get(i).getFields().stream().anyMatch(f -> beforeName.equals(f.getName())));
            assertTrue(after.getRows().get(i).getFields().stream().anyMatch(f -> "A".equals(f.getName())));
        }
        new MySQLUndoUpdateExecutor(executor.buildUndoItem(before, after)).executeOn(connectionProxy);
        assertRows(42, 84, 126);
        try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM shop.sku WHERE a = '2022-02-02 01:02:03'")) {
            assertTrue(rows.next());
            assertEquals(3, rows.getInt(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"`shop`.`sku`.`1E3`", "shop.sku.`1E3`", "`shop`.sku.`1E3`", "shop.`sku`.`1E3`"})
    void testQualifiedUpdateImagesAndUndo(String column) throws SQLException {
        String sql = "UPDATE shop.sku SET " + column + " = 43 WHERE id = 1";
        SQLRecognizer recognizer =
                SQLVisitorFactory.get(sql, JdbcConstants.MYSQL).get(0);
        UpdateExecutor<Integer, Statement> executor = spy(new UpdateExecutor<>(statementProxy, null, recognizer));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        assertEquals(Collections.singletonMap(1, 42), imageValues(before));
        assertEquals(1, statement.executeUpdate(sql));
        TableRecords after = executor.afterImage(before);
        assertEquals(Collections.singletonMap(1, 43), imageValues(after));
        connection.commit();
        new MySQLUndoUpdateExecutor(executor.buildUndoItem(before, after)).executeOn(connectionProxy);
        connection.commit();
        assertRows(42, 84, 126);
    }

    @Test
    void testDeleteImageAndUndo() throws SQLException {
        String sql = "DELETE FROM shop.sku WHERE id = 1";
        SQLRecognizer recognizer =
                SQLVisitorFactory.get(sql, JdbcConstants.MYSQL).get(0);
        DeleteExecutor<Integer, Statement> executor = spy(new DeleteExecutor<>(statementProxy, null, recognizer));
        doReturn(tableMeta).when(executor).getTableMeta(anyString());
        TableRecords before = executor.beforeImage();
        assertEquals(Collections.singletonMap(1, 42), imageValues(before));
        assertEquals(1, statement.executeUpdate(sql));
        connection.commit();
        try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM shop.sku WHERE id = 1")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
        new MySQLUndoDeleteExecutor(executor.buildUndoItem(before, executor.afterImage(before)))
                .executeOn(connectionProxy);
        connection.commit();
        assertRows(42, 84, 126);
    }

    private static Map<Integer, Integer> imageValues(TableRecords image) {
        return imageValues(image, "1E3");
    }

    private static Map<Integer, Integer> imageValues(TableRecords image, String columnName) {
        Map<Integer, Integer> values = new HashMap<>();
        image.getRows().forEach(row -> {
            Map<String, Object> fields = new HashMap<>();
            for (Field field : row.getFields()) {
                fields.put(field.getName(), field.getValue());
            }
            values.put((Integer) fields.get("ID"), (Integer) fields.get(columnName));
        });
        return values;
    }

    private static Map<Integer, Integer> values(int first, int second) {
        Map<Integer, Integer> values = new HashMap<>();
        values.put(1, first);
        values.put(2, second);
        return values;
    }

    private void assertRows(int first, int second, int third) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT id, `1E3`, `desc` FROM shop.sku ORDER BY id")) {
            int id = 0;
            for (int expected : new int[] {first, second, third}) {
                assertTrue(rows.next());
                assertEquals(++id, rows.getInt(1));
                assertEquals(expected, rows.getInt(2));
                assertEquals(id * 10, rows.getInt(3));
            }
            assertFalse(rows.next());
        }
    }
}
