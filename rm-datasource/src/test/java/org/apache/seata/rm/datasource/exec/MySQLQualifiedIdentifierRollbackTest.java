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

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.DefaultValues;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataCompareUtils;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.SqlGenerateUtils;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.BranchUndoLog;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.UndoExecutorFactory;
import org.apache.seata.rm.datasource.undo.UndoLogParser;
import org.apache.seata.rm.datasource.undo.UndoLogParserFactory;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.druid.mariadb.MariadbUpdateRecognizer;
import org.apache.seata.sqlparser.druid.mysql.MySQLUpdateRecognizer;
import org.apache.seata.sqlparser.druid.polardbx.PolarDBXUpdateRecognizer;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.apache.seata.sqlparser.util.ColumnUtils;
import org.apache.seata.sqlparser.util.JdbcConstants;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Regression test for apache/incubator-seata#8475 with both onlyCareUpdateColumns settings.
 * A literal dot belongs to the quoted column name.
 * H2 executes the SQL. The data source and metadata lookup are local fixtures. No TC is contacted.
 */
class MySQLQualifiedIdentifierRollbackTest {
    private static final String XID = "127.0.0.1:8091:8475";

    @Test
    void physicalImageNamesDoNotChangeTheLegacyRecognizerContract() {
        String sql = "UPDATE shop.sku SET shop.sku.price = 1, `shop`.`sku`.`sku.price` = 2, "
                + "shop.sku.`a``b` = 3, shop.sku.intersect = 4";
        SQLStatement ast = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL).get(0);
        for (MySQLUpdateRecognizer recognizer : Arrays.asList(
                new MySQLUpdateRecognizer(sql, ast),
                new MariadbUpdateRecognizer(sql, ast),
                new PolarDBXUpdateRecognizer(sql, ast))) {
            assertEquals("shop.sku.price", recognizer.getUpdateColumnsUnEscape().get(0));
            assertEquals(
                    Arrays.asList("price", "sku.price", "a`b", "intersect"), recognizer.getUpdateColumnNamesForImage());
        }
        assertEquals("`a``b`", ColumnUtils.escapePhysicalColumnName("a`b", JdbcConstants.MYSQL));
        assertEquals("`sku.price`", ColumnUtils.escapePhysicalColumnName("sku.price", JdbcConstants.MYSQL));
        TableMeta legacyMeta = metadata("id", "desc");
        assertEquals("`desc`", ColumnUtils.escapeUndoColumnName("`desc`", JdbcConstants.MYSQL, legacyMeta));
        legacyMeta.getAllColumns().put("`desc`", new ColumnMeta());
        assertEquals("```desc```", ColumnUtils.escapeUndoColumnName("`desc`", JdbcConstants.MYSQL, legacyMeta));
        String extensionSql = "UPDATE shop.sku SET shop.sku.price = 1";
        SQLStatement extensionAst =
                SQLUtils.parseStatements(extensionSql, JdbcConstants.MYSQL).get(0);
        MySQLUpdateRecognizer extension = new MySQLUpdateRecognizer(extensionSql, extensionAst) {
            @Override
            public List<String> getUpdateColumns() {
                return Collections.singletonList("extension_price");
            }
        };
        assertEquals(Collections.singletonList("extension_price"), extension.getUpdateColumnsUnEscape());
        assertNull(extension.getUpdateColumnNamesForImage());
        MySQLUpdateRecognizer unescapeExtension = new MySQLUpdateRecognizer(extensionSql, extensionAst) {
            @Override
            public List<String> getUpdateColumnsUnEscape() {
                return Collections.singletonList("extension_unescaped");
            }
        };
        assertNull(unescapeExtension.getUpdateColumnNamesForImage());
        String joinSql = "UPDATE t1 JOIN t2 ON t1.id = t2.id SET t1.price = 1";
        MySQLUpdateRecognizer join = new MySQLUpdateRecognizer(
                joinSql, SQLUtils.parseStatements(joinSql, JdbcConstants.MYSQL).get(0));
        assertEquals(Collections.singletonList("t1.price"), join.getUpdateColumnsUnEscape());
        assertNull(join.getUpdateColumnNamesForImage());
    }

    @Test
    void ambiguousAnsiQuotesRetainTheLegacyPathOrFailBeforeDml() {
        String mixed = "UPDATE shop.sku SET \"a\\b\" = 1, `sku.price` = 2";
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(
                mixed, SQLUtils.parseStatements(mixed, JdbcConstants.MYSQL).get(0));
        assertThrows(NotSupportYetException.class, recognizer::getUpdateColumnNamesForImage);
    }

    @Test
    void legacyExtensionDoesNotReinterpretAnotherStatementsPhysicalName() {
        String sql = "UPDATE sku SET `sku.price` = 43";
        SQLStatement ast = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL).get(0);
        SQLRecognizer physical = new MySQLUpdateRecognizer(sql, ast);
        SQLRecognizer legacy = new MySQLUpdateRecognizer(sql, ast) {
            @Override
            public List<String> getUpdateColumnsUnEscape() {
                return Collections.singletonList("price");
            }
        };
        TableMeta meta = metadata("id", "sku.price");
        meta.getAllColumns().put("untouched", new ColumnMeta());
        for (List<SQLRecognizer> batch :
                Arrays.asList(Arrays.asList(legacy, physical), Arrays.asList(physical, legacy))) {
            MultiUpdateExecutor<Integer, Statement> executor =
                    new MultiUpdateExecutor<Integer, Statement>(null, null, batch) {
                        @Override
                        protected String getDbType() {
                            return JdbcConstants.MYSQL;
                        }
                    };
            List<String> columns = executor.getUpdateImageColumns(meta, batch);
            assertTrue(columns.stream().anyMatch("`sku.price`"::equalsIgnoreCase));
            assertTrue(columns.contains("price") || columns.contains("`PRICE`"));
            SQLRecognizer ambiguous = new MySQLUpdateRecognizer(sql, ast) {
                @Override
                public List<String> getUpdateColumnNamesForImage() {
                    return null;
                }
            };
            List<SQLRecognizer> mixed = Arrays.asList(ambiguous, physical);
            if (!columns.contains("`untouched`")) {
                assertThrows(NotSupportYetException.class, () -> executor.getUpdateImageColumns(meta, mixed));
            } else {
                // A full projection contains both physical names independently of the SPI.
                assertEquals(columns, executor.getUpdateImageColumns(meta, mixed));
            }
        }
    }

    @Test
    void newReaderRestoresLegacyMultiUpdateWithAsymmetricImages() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL";
        try (Connection raw = DriverManager.getConnection(url, "sa", "");
                Statement sql = raw.createStatement()) {
            sql.execute("CREATE SCHEMA shop");
            sql.execute("CREATE TABLE shop.sku (id INT PRIMARY KEY, price INT, quantity INT)");
            sql.executeUpdate("INSERT INTO shop.sku VALUES (1, 10, 42), (2, 20, 84), (3, 30, 126)");
            TableMeta meta = metadata("id", "quantity");
            meta.getColumnMeta("price").setOnUpdate(true);
            SQLUndoLog log = new SQLUndoLog();
            log.setTableName("shop.sku");
            log.setSqlType(SQLType.UPDATE);
            // With onlyCareUpdateColumns, 2.6/2.7 omitted implicit ON UPDATE columns from the after image.
            try (ResultSet before = sql.executeQuery("SELECT id, price, quantity FROM shop.sku WHERE id <= 2")) {
                log.setBeforeImage(TableRecords.buildRecords(meta, before));
            }
            sql.executeUpdate("UPDATE shop.sku SET price = price + 1, quantity = quantity + 1 WHERE id <= 2");
            try (ResultSet after = sql.executeQuery("SELECT id, quantity FROM shop.sku WHERE id <= 2")) {
                log.setAfterImage(TableRecords.buildRecords(meta, after));
            }
            ConnectionProxy proxy = mock(ConnectionProxy.class);
            when(proxy.getTargetConnection()).thenReturn(raw);
            when(proxy.getDbType()).thenReturn(JdbcConstants.MYSQL);
            raw.setAutoCommit(false);
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            byte[] bytes = encode(parser, Collections.singletonList(log));
            SQLUndoLog decoded = parser.decode(bytes).getSqlUndoLogs().get(0);
            decoded.setTableMeta(meta);
            UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, decoded).executeOn(proxy);
            raw.commit();
            assertRows(sql, "id", "quantity", 42, 84);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE sku SET price = 11, `sku.price` = 42 WHERE id = 1",
                "UPDATE sku SET price = 11 WHERE id = 1;UPDATE sku SET `sku.price` = 99 WHERE id = 99",
                "UPDATE sku SET price = 11 WHERE id = 1"
            })
    void oldReaderMustNotAssignTheUnchangedLiteralToPrice(String update) throws Exception {
        try (Connection raw = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
                Statement sql = raw.createStatement()) {
            sql.execute("CREATE SCHEMA shop");
            sql.execute("SET SCHEMA shop");
            sql.execute("CREATE TABLE sku (id INT PRIMARY KEY, price INT, `sku.price` INT)");
            sql.executeUpdate("INSERT INTO sku VALUES (1, 10, 42), (2, 20, 84), (3, 30, 126)");
            raw.setAutoCommit(false);
            TableMeta meta = metadata("id", "sku.price");
            DataSourceProxy ds = mock(DataSourceProxy.class);
            when(ds.getDbType()).thenReturn(JdbcConstants.MYSQL);
            ConnectionProxy proxy = new ConnectionProxy(ds, raw);
            StatementProxy<Statement> statement = new StatementProxy<>(proxy, sql);
            List<SQLRecognizer> batch = SQLVisitorFactory.get(update, JdbcConstants.MYSQL);
            AbstractDMLBaseExecutor<Integer, Statement> executor = batch.size() == 1
                    ? spy(new UpdateExecutor<>(statement, null, batch.get(0)))
                    : spy(new MultiUpdateExecutor<>(statement, null, batch));
            doReturn(meta).when(executor).getTableMeta(anyString());
            TableRecords before = executor.beforeImage();
            sql.executeUpdate(update);
            executor.prepareUndoLog(before, executor.afterImage(before));
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            byte[] bytes = encode(parser, proxy.getContext().getUndoItems());
            raw.commit();
            SQLUndoLog log = parser.decode(bytes).getSqlUndoLogs().get(0);
            log.setTableMeta(meta);
            assertPrePrProjection(raw, log);

            // 2.6 validates SELECT * and both 2.6 and 2.7 render SET in before-image order.
            List<Field> values = log.getBeforeImage().getRows().get(0).nonPrimaryKeys();
            String assignments = values.stream()
                    .map(f -> ColumnUtils.addEscape(f.getName(), JdbcConstants.MYSQL) + " = ?")
                    .collect(Collectors.joining(", "));
            try (PreparedStatement undo = raw.prepareStatement("UPDATE sku SET " + assignments + " WHERE id = 1")) {
                for (int i = 0; i < values.size(); i++) {
                    undo.setObject(i + 1, values.get(i).getValue());
                }
                assertEquals(1, undo.executeUpdate());
            }
            assertRows(sql, "id", "sku.price", 42, 84);
            raw.rollback();

            UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, log).executeOn(proxy);
            assertRows(sql, "id", "sku.price", 42, 84);
            SQLUndoLog replay = parser.decode(bytes).getSqlUndoLogs().get(0);
            replay.setTableMeta(meta);
            UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, replay).executeOn(proxy);
            assertRows(sql, "id", "sku.price", 42, 84);
        }
    }

    @ParameterizedTest
    @CsvSource({"'id, \"`PRICE`\", price', 42", "'price, \"`PRICE`\", id', 43"})
    void legacyBatchMustNotPairDifferentPhysicalColumnsAtTheSamePosition(String beforeColumns, int value)
            throws Exception {
        try (Connection raw = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
                Statement sql = raw.createStatement()) {
            sql.execute("CREATE SCHEMA shop");
            sql.execute("CREATE TABLE shop.sku (id INT PRIMARY KEY, price INT, \"`PRICE`\" INT)");
            sql.executeUpdate("INSERT INTO shop.sku VALUES (1, 10, 42), (2, 20, 84)");
            TableMeta meta = metadata("id", "`price`");
            SQLUndoLog log = new SQLUndoLog();
            log.setSqlType(SQLType.UPDATE);
            log.setTableName("shop.sku");
            // 2.6 and 2.7 sorted the before projection but built the after projection from a HashSet.
            try (ResultSet rows = sql.executeQuery("SELECT " + beforeColumns + " FROM shop.sku")) {
                log.setBeforeImage(TableRecords.buildRecords(meta, rows));
            }
            sql.executeUpdate("UPDATE shop.sku SET price = 11, \"`PRICE`\" = " + value + " WHERE id = 1");
            sql.executeUpdate("UPDATE shop.sku SET price = 21 WHERE id = 2");
            try (ResultSet rows = sql.executeQuery("SELECT id, price, \"`PRICE`\" FROM shop.sku")) {
                log.setAfterImage(TableRecords.buildRecords(meta, rows));
            }
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            SQLUndoLog decoded = parser.decode(encode(parser, Collections.singletonList(log)))
                    .getSqlUndoLogs()
                    .get(0);
            decoded.setTableMeta(meta);
            // H2 1.4 interprets a doubled backtick as a double quote. Translate just this
            // physical identifier at the JDBC boundary, after Seata has built both queries.
            Connection jdbc = mock(Connection.class);
            when(jdbc.prepareStatement(anyString())).thenAnswer(call -> {
                String statement = call.getArgument(0);
                return raw.prepareStatement(statement.replace("```PRICE```", "\"`PRICE`\""));
            });
            ConnectionProxy proxy = mock(ConnectionProxy.class);
            when(proxy.getTargetConnection()).thenReturn(jdbc);
            when(proxy.getDbType()).thenReturn(JdbcConstants.MYSQL);
            UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, decoded).executeOn(proxy);
            try (ResultSet rows = sql.executeQuery("SELECT id, price, \"`PRICE`\" FROM shop.sku ORDER BY id")) {
                for (int id = 1; id <= 2; id++) {
                    assertTrue(rows.next());
                    assertEquals(id, rows.getInt(1));
                    assertEquals(id * 10, rows.getInt(2));
                    assertEquals(id * 42, rows.getInt(3));
                }
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void missingBacktickColumnsMustNotOverwriteMatchingDataInAReplacementTable() throws Exception {
        try (Connection raw = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
                Statement sql = raw.createStatement()) {
            // Double quotes delimit the H2 identifiers. The backticks are part of their JDBC names.
            sql.execute("CREATE SCHEMA shop");
            sql.execute("CREATE TABLE shop.sku (\"`ID`\" INT PRIMARY KEY, \"`PRICE`\" INT)");
            sql.executeUpdate("INSERT INTO shop.sku VALUES (1, 42)");
            TableMeta original = metadata("`id`", "`price`");
            original.getAllColumns().remove("PRICE");
            SQLUndoLog log = new SQLUndoLog();
            log.setSqlType(SQLType.UPDATE);
            log.setTableName("shop.sku");
            try (ResultSet rows = sql.executeQuery("SELECT * FROM shop.sku")) {
                log.setBeforeImage(TableRecords.buildRecords(original, rows));
            }
            sql.executeUpdate("UPDATE shop.sku SET \"`PRICE`\" = 43 WHERE \"`ID`\" = 1");
            try (ResultSet rows = sql.executeQuery("SELECT * FROM shop.sku")) {
                log.setAfterImage(TableRecords.buildRecords(original, rows));
            }
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            byte[] bytes = encode(parser, Collections.singletonList(log));

            // Both values match the after image, but neither physical column exists anymore.
            sql.execute("DROP TABLE shop.sku");
            sql.execute("CREATE TABLE shop.sku (id INT PRIMARY KEY, price INT)");
            sql.executeUpdate("INSERT INTO shop.sku VALUES (1, 43)");
            SQLUndoLog decoded = parser.decode(bytes).getSqlUndoLogs().get(0);
            decoded.setTableMeta(metadata("id", "price"));
            assertImage(decoded.getBeforeImage(), "`ID`", "`PRICE`", 42);
            assertImage(decoded.getAfterImage(), "`ID`", "`PRICE`", 43);
            ConnectionProxy proxy = mock(ConnectionProxy.class);
            when(proxy.getTargetConnection()).thenReturn(raw);
            when(proxy.getDbType()).thenReturn(JdbcConstants.MYSQL);
            SQLException error = assertThrows(
                    SQLException.class, () -> UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, decoded)
                            .executeOn(proxy));
            assertTrue(error.getMessage().contains("Ambiguous"));
            try (ResultSet rows = sql.executeQuery("SELECT price FROM shop.sku WHERE id = 1")) {
                assertTrue(rows.next());
                assertEquals(43, rows.getInt(1));
            }
        }
    }

    @ParameterizedTest(name = "{0} via {1}")
    @CsvSource({
        "quantity, statement",
        "quantity, multi",
        "desc, prepared",
        "quantity, numericPk",
        "1E3, statement",
        "1E3, prepared",
        "1E3, multi",
        "sku.price, statement",
        "sku.price, prepared",
        "sku.price, multi",
        "intersect, statement",
        "intersect, prepared",
        "intersect, multi",
        "sku.price, unqualified",
        "sku.price, alias",
        "sku.price, dottedPk",
        "sku.price, ansi",
        "sku.price, ansiBatch",
        "intersect, ansiWhere",
        "intersect, ansiPrepared",
        "intersect, ansiMulti",
        "' price', ansiBatch",
        "quantity, dottedPk",
        "quantity, shadowedPk",
        "sku.price, quotedUndo"
    })
    void undoMustRestoreTheQuotedLeaf(String leaf, String mode) throws Exception {
        String pk;
        if ("shadowedPk".equals(mode)) {
            pk = "sku.price";
        } else {
            pk = "dottedPk".equals(mode) ? "id.part" : "numericPk".equals(mode) ? "1E3" : "id";
        }
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL";
        try (Connection raw = DriverManager.getConnection(url, "sa", "");
                Statement sql = raw.createStatement();
                MockedStatic<TableMetaCacheFactory> factory = mockStatic(TableMetaCacheFactory.class)) {
            sql.execute("CREATE SCHEMA shop");
            sql.execute("CREATE TABLE shop.sku (`" + pk + "` INT PRIMARY KEY, price INT, `" + leaf + "` INT)");
            sql.executeUpdate("INSERT INTO shop.sku VALUES (1, 10, 42), (2, 20, 84), (3, 30, 126)");
            raw.setAutoCommit(false);

            TableMeta meta = metadata(pk, leaf);
            DataSourceProxy ds = mock(DataSourceProxy.class);
            when(ds.getDbType()).thenReturn(JdbcConstants.MYSQL);
            when(ds.getResourceId()).thenReturn("shop");
            TableMetaCache cache = mock(TableMetaCache.class);
            factory.when(() -> TableMetaCacheFactory.getTableMetaCache(JdbcConstants.MYSQL))
                    .thenReturn(cache);
            when(cache.getTableMeta(eq(raw), anyString(), eq("shop"))).thenReturn(meta);
            ConnectionProxy proxy = new ConnectionProxy(ds, raw);

            update(proxy, pk, leaf, mode);
            List<SQLUndoLog> logs = proxy.getContext().getUndoItems();
            assertEquals(1, logs.size());
            assertTrue(logs.get(0).hasPhysicalUpdateColumns());
            if ("quotedUndo".equals(mode)) {
                // A quoted key in the before image has an unambiguous physical counterpart in the after image.
                logs.get(0).getBeforeImage().getRows().forEach(row -> row.primaryKeys()
                        .forEach(key ->
                                key.setName(ColumnUtils.escapePhysicalColumnName(key.getName(), JdbcConstants.MYSQL))));
            }
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            byte[] bytes = encode(parser, logs);
            raw.commit();
            assertRows(sql, pk, leaf, 43, isMultiRow(mode) ? 85 : 84);

            SQLUndoLog log = parser.decode(bytes).getSqlUndoLogs().get(0);
            log.setTableMeta(meta);
            // The marker belongs in undo_log.context, never in the serialized images.
            assertFalse(log.hasPhysicalUpdateColumns());
            // Inspect the serialized images before the new reader can normalize anything.
            String beforeLeaf = "sku.price".equals(leaf) || " price".equals(leaf) ? "`" + leaf + "`" : leaf;
            String beforeKey = "shadowedPk".equals(mode) || "quotedUndo".equals(mode) ? "`" + pk + "`" : pk;
            assertImage(log.getBeforeImage(), beforeKey, beforeLeaf, 42);
            assertImage(log.getAfterImage(), pk, leaf, 43);
            if ("id".equals(pk) && !"quotedUndo".equals(mode) && !"intersect".equals(leaf)) {
                assertPrePrProjection(raw, log);
            }
            boolean onlyCare = ConfigurationFactory.getInstance()
                    .getBoolean(
                            ConfigurationKeys.TRANSACTION_UNDO_ONLY_CARE_UPDATE_COLUMNS,
                            DefaultValues.DEFAULT_ONLY_CARE_UPDATE_COLUMNS);
            for (TableRecords image : Arrays.asList(log.getBeforeImage(), log.getAfterImage())) {
                assertEquals(
                        !onlyCare || "ansiBatch".equals(mode),
                        image.getRows().get(0).getFields().stream()
                                .anyMatch(field -> "PRICE".equalsIgnoreCase(field.getName())));
            }
            UndoExecutorFactory.getUndoExecutor(JdbcConstants.MYSQL, log).executeOn(proxy);
            raw.commit();
            assertAll(
                    () -> assertRows(sql, pk, leaf, 42, 84),
                    () -> assertImage(log.getBeforeImage(), pk, leaf, 42),
                    () -> assertImage(log.getAfterImage(), pk, leaf, 43));
        }
    }

    private byte[] encode(UndoLogParser parser, List<SQLUndoLog> logs) {
        BranchUndoLog branch = new BranchUndoLog();
        branch.setXid(XID);
        branch.setBranchId(1L);
        branch.setSqlUndoLogs(logs);
        return parser.encode(branch);
    }

    // The 2.x base of this PR already quotes digit-leading columns (#8474).
    // Exercise its validation SELECT using the decoded JDBC names, without the new undo renderer.
    private void assertPrePrProjection(Connection connection, SQLUndoLog log) throws SQLException {
        TableRecords before = log.getBeforeImage();
        TableMeta meta = before.getTableMeta();
        List<String> keys = meta.getPrimaryKeyOnlyName();
        String columns = before.getRows().get(0).getFields().stream()
                .map(field -> ColumnUtils.addEscape(field.getName(), JdbcConstants.MYSQL))
                .collect(Collectors.joining(", "));
        String query = SqlGenerateUtils.buildSQLByPKs(
                "SELECT " + columns + " FROM " + log.getTableName() + " WHERE",
                "FOR UPDATE",
                keys,
                before.size(),
                JdbcConstants.MYSQL);
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            SqlGenerateUtils.setParamForPk(before.pkRows(), keys, statement);
            try (ResultSet rows = statement.executeQuery()) {
                TableRecords current = TableRecords.buildRecords(meta, rows);
                assertTrue(DataCompareUtils.isRecordsEquals(log.getAfterImage(), current)
                        .getResult());
            }
        }
    }

    private boolean isMultiRow(String mode) {
        return "multi".equals(mode) || "quotedUndo".equals(mode) || "ansiMulti".equals(mode);
    }

    private void update(ConnectionProxy proxy, String pk, String leaf, String mode) throws Exception {
        String prefix = "UPDATE shop.sku SET `shop`.`sku`.`" + leaf + "` = ";
        boolean ansiWhere = "ansiWhere".equals(mode) || "ansiPrepared".equals(mode) || "ansiMulti".equals(mode);
        String predicate = ansiWhere ? " WHERE \"ID\" = " : " WHERE `" + pk + "` = ";
        if ("unqualified".equals(mode) || "ansiBatch".equals(mode) || ansiWhere) {
            prefix = "UPDATE shop.sku SET `" + leaf + "` = ";
        } else if ("alias".equals(mode)) {
            prefix = "UPDATE shop.sku s SET s.`" + leaf + "` = ";
        } else if ("ansi".equals(mode)) {
            prefix = "UPDATE shop.sku SET \"" + leaf.toUpperCase(Locale.ROOT) + "\" = ";
        }
        String oldXid = RootContext.unbind();
        BranchType oldType = RootContext.unbindBranchType();
        try {
            RootContext.bind(XID);
            RootContext.bindBranchType(BranchType.AT);
            if ("prepared".equals(mode) || "ansiPrepared".equals(mode)) {
                try (PreparedStatement statement = proxy.prepareStatement(prefix + "?" + predicate + "?")) {
                    statement.setInt(1, 43);
                    statement.setInt(2, 1);
                    statement.executeUpdate();
                }
            } else {
                try (Statement statement = proxy.createStatement()) {
                    String second = isMultiRow(mode) ? ";" + prefix + "85" + predicate + "2" : "";
                    if ("ansiBatch".equals(mode)) {
                        // No matching row. A lost literal leaf would make both images identical.
                        second = ";UPDATE shop.sku SET \"PRICE\" = LENGTH('a\\b') WHERE id = 99";
                    }
                    statement.executeUpdate(prefix + "43" + predicate + "1" + second);
                }
            }
        } finally {
            RootContext.unbindBranchType();
            RootContext.unbind();
            if (oldXid != null) {
                RootContext.bind(oldXid);
            }
            if (oldType != null) {
                RootContext.bindBranchType(oldType);
            }
        }
    }

    private TableMeta metadata(String pk, String leaf) {
        TableMeta meta = new TableMeta();
        meta.setTableName("sku");
        meta.setOriginalTableName("shop.sku");
        for (String name : Arrays.asList(pk.toUpperCase(Locale.ROOT), "PRICE", leaf.toUpperCase(Locale.ROOT))) {
            ColumnMeta column = new ColumnMeta();
            column.setColumnName(name);
            column.setDataType(Types.INTEGER);
            meta.getAllColumns().put(name, column);
        }
        IndexMeta primary = new IndexMeta();
        primary.setIndextype(IndexType.PRIMARY);
        primary.setValues(Collections.singletonList(meta.getColumnMeta(pk.toUpperCase(Locale.ROOT))));
        meta.getAllIndexes().put("PRIMARY", primary);
        return meta;
    }

    private void assertRows(Statement sql, String pk, String leaf, int first, int second) throws Exception {
        try (ResultSet rs =
                sql.executeQuery("SELECT `" + pk + "`, price, `" + leaf + "` FROM shop.sku ORDER BY `" + pk + "`")) {
            int id = 0;
            for (int expected : new int[] {first, second, 126}) {
                assertTrue(rs.next());
                assertEquals(++id, rs.getInt(1));
                assertEquals(id * 10, rs.getInt(2), "price must remain unchanged");
                assertEquals(expected, rs.getInt(3), "literal column " + leaf + " at id " + id);
            }
            assertFalse(rs.next());
        }
    }

    private void assertImage(TableRecords records, String pk, String leaf, int expected) {
        assertTrue(
                records.getRows().stream()
                        .anyMatch(row -> row.getFields().stream()
                                        .anyMatch(f -> pk.equalsIgnoreCase(f.getName())
                                                && Integer.valueOf(1).equals(f.getValue()))
                                && row.getFields().stream()
                                        .anyMatch(f -> leaf.equalsIgnoreCase(f.getName())
                                                && Integer.valueOf(expected).equals(f.getValue()))),
                "Image must contain the literal column " + leaf + "=" + expected + " for id 1");
    }
}
