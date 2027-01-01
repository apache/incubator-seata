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

import org.apache.seata.core.context.RootContext;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.UndoExecutorFactory;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Set SEATA_MYSQL_TEST_URL to a JDBC URL ending in a test database name (no query parameters),
 * and SEATA_MYSQL_TEST_USER / SEATA_MYSQL_TEST_PASSWORD to credentials with CREATE and DROP privileges.
 */
@EnabledIfEnvironmentVariable(named = "SEATA_MYSQL_TEST_URL", matches = "jdbc:mysql://.+")
class MySQLYearPrimaryKeyIntegrationTest {

    private final DataSourceProxy dataSource = mock(DataSourceProxy.class);

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void captureImagesAndUndo(boolean yearIsDateType, boolean useServerPrepStmts) throws SQLException {
        String url = System.getenv("SEATA_MYSQL_TEST_URL") + "?yearIsDateType=" + yearIsDateType
                + "&useServerPrepStmts=" + useServerPrepStmts;
        when(dataSource.getDbType()).thenReturn("mysql");
        when(dataSource.getResourceId()).thenReturn(url);
        try (Connection connection = openConnection(url)) {
            connection.setAutoCommit(false);
            assertAll(
                    () -> checkInsert(connection, "yr", "(0,10)", "('0',30,'new')", "2000"),
                    () -> checkInsert(connection, "yr", null, "('0',30,'new')", "2000"),
                    () -> checkInsert(connection, "yr", "(2000,10)", "(0,30,'new')", "0"),
                    () -> checkInsert(connection, "yr", null, "(24,30,'a'),(2025,40,'b')", "2024,2025"),
                    () -> checkInsert(connection, "yr", "(0,10)", "(?,30,'new')", "2000", "0"),
                    () -> checkInsert(connection, "yr", null, "(?,30,'a'),(?,40,'b')", "2024,2025", 24, 2025),
                    () -> checkInsert(connection, "yr", null, "('69',30,'a'),(70,40,'b')", "2069,1970"),
                    () -> checkInsert(
                            connection,
                            "yr,id",
                            "(0,24)",
                            "(?,24,'a'),(?,25,'b'),(?,26,'c'),(?,27,'d'),(?,28,'e')",
                            "2000_24,0_25,0_26,1999_27,2025_28",
                            "00",
                            "0000",
                            0,
                            "99",
                            "2025"),
                    () -> checkStatement(
                            connection,
                            "yr",
                            "(2024,10)",
                            "2025",
                            (proxy, table) -> execute(
                                    proxy, "INSERT INTO " + table + " (id,yr,note) VALUES (? + 0, ?, 'new')", 24, 25)),
                    () -> checkStatement(
                            connection,
                            "yr",
                            "(2024,10)",
                            "2025",
                            (proxy, table) -> execute(
                                    proxy, "INSERT INTO " + table + " (note,yr,id) VALUES ('?', ?, ?)", 25, 24)),
                    () -> checkStatement(connection, "yr,id", "(2022,1)", "2024_1,2024_2", (proxy, table) -> {
                        try (PreparedStatement ps =
                                proxy.prepareStatement("INSERT INTO " + table + " VALUES (?,?,?)")) {
                            ps.setInt(1, 22);
                            ps.setInt(1, 24);
                            ps.setInt(2, 1);
                            ps.setString(3, "first");
                            ps.addBatch();
                            ps.setInt(2, 2);
                            ps.setString(3, "second");
                            ps.addBatch();
                            ps.executeBatch();
                        }
                    }),
                    () -> checkStatement(
                            connection,
                            "yr",
                            "(0,10),(2000,20)",
                            "0",
                            (proxy, table) -> executeIntegerZero(
                                    proxy, "UPDATE " + table + " SET id=99, note='changed' WHERE yr=?")),
                    () -> checkStatement(
                            connection,
                            "yr",
                            "(0,10),(2000,20)",
                            "0",
                            (proxy, table) -> executeIntegerZero(proxy, "DELETE FROM " + table + " WHERE yr=?")),
                    () -> checkStatement(
                            connection, "yr", null, "2000", (proxy, table) -> execute(proxy, upsert(table), "0")),
                    () -> checkStatement(
                            connection, "yr", null, "0", (proxy, table) -> executeIntegerZero(proxy, upsert(table))),
                    () -> checkStatement(
                            connection, "yr", "(0,10)", "2000", (proxy, table) -> execute(proxy, upsert(table), "0")),
                    () -> checkStatement(connection, "yr", null, "2024,2025", this::upsertBatch),
                    () -> checkStatement(connection, "yr", "(2024,10)", "2024,2025", this::upsertBatch),
                    () -> checkStatement(
                            connection,
                            "yr",
                            "(2024,10)",
                            "2025",
                            (proxy, table) -> execute(
                                    proxy,
                                    "INSERT IGNORE INTO " + table + " VALUES (24,99,'ignored'),(2025,30,'new')")),
                    () -> checkGeneratedKey(connection, "VALUES (24,0,'new')"),
                    () -> checkGeneratedKey(connection, "(yr,note) VALUES (24,'new')"),
                    () -> checkGeneratedKey(connection, "VALUES (24,NULL,'new')"),
                    () -> checkGeneratedKey(connection, "VALUES (24,?,'new')"),
                    () -> checkFailedInsert(connection, url),
                    () -> checkRange(connection, "STRICT_ALL_TABLES"),
                    () -> checkRange(connection, ""));
        }
    }

    private Connection openConnection(String url) throws SQLException {
        return DriverManager.getConnection(
                url, System.getenv("SEATA_MYSQL_TEST_USER"), System.getenv("SEATA_MYSQL_TEST_PASSWORD"));
    }

    private void checkGeneratedKey(Connection connection, String values) throws SQLException {
        checkStatement(connection, "id,yr", "(2024,0)", "2024_37", true, (proxy, table) -> {
            String sql = "INSERT INTO " + table + " " + values;
            try (PreparedStatement ps = proxy.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                if (values.contains("?")) {
                    ps.setObject(1, null);
                }
                assertThat(ps.executeUpdate()).isEqualTo(1);
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    assertThat(keys.getInt(1)).isEqualTo(37);
                    assertThat(keys.next()).isFalse();
                }
            }
        });
    }

    private void checkFailedInsert(Connection connection, String url) throws SQLException {
        String table = "year_test_" + UUID.randomUUID().toString().replace("-", "");
        ConnectionProxy proxy = new ConnectionProxy(dataSource, connection);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table
                    + " (yr YEAR, id SMALLINT, note VARCHAR(10), PRIMARY KEY (yr,id)) ENGINE=InnoDB");
            try {
                // Keep earlier work uncommitted to detect a rollback of the entire transaction.
                statement.executeUpdate("INSERT INTO " + table + " VALUES (2024,1,'kept')");
                RootContext.bind("127.0.0.1:8091:123");
                try (Statement st = proxy.createStatement()) {
                    // MySQL rounds 1.5 to 2 on INSERT, but JDBC binds 1 for the SMALLINT image lookup.
                    SQLException failure = assertThrows(
                            SQLException.class,
                            () -> st.executeUpdate("INSERT INTO " + table + " VALUES (24,1.5,'failed')"));
                    assertThat(failure.getMessage()).contains("after-image");
                    assertThat(st.getUpdateCount()).isEqualTo(1);
                } finally {
                    RootContext.unbind();
                }
                assertThat(proxy.getContext().hasLockKey()).isFalse();
                assertThat(proxy.getContext().getUndoItems()).isEmpty();
                proxy.commit();
                try (Connection observer = openConnection(url);
                        Statement query = observer.createStatement()) {
                    assertThat(readRows(query, table)).containsExactly("2024:1:kept");
                }
            } finally {
                statement.execute("DROP TABLE " + table);
            }
        }
    }

    private String upsert(String table) {
        return "INSERT INTO " + table + " (yr,id,note) VALUES (?,30,'new') ON DUPLICATE KEY UPDATE id=30";
    }

    private void upsertBatch(ConnectionProxy proxy, String table) throws SQLException {
        try (PreparedStatement ps = proxy.prepareStatement(upsert(table))) {
            ps.setInt(1, 24);
            ps.addBatch();
            ps.setInt(1, 2025);
            ps.addBatch();
            ps.executeBatch();
        }
    }

    private void executeIntegerZero(ConnectionProxy proxy, String sql) throws SQLException {
        try (PreparedStatement ps = proxy.prepareStatement(sql)) {
            ps.setObject(1, "0", Types.INTEGER);
            ps.executeUpdate();
        }
    }

    private void checkRange(Connection connection, String sqlMode) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION sql_mode='" + sqlMode + "'");
        }
        List<Object> inputs = new ArrayList<>(Arrays.asList(0, "0", "00", "000", "0000"));
        for (int year = 1; year <= 99; year++) {
            inputs.add(year);
            inputs.add(String.valueOf(year));
            if (year < 10) {
                inputs.add("0" + year);
            }
        }
        for (int year = 1901; year <= 2155; year++) {
            inputs.add(year);
            inputs.add(String.valueOf(year));
        }
        StringJoiner values = new StringJoiner(",");
        StringJoiner keys = new StringJoiner(",");
        int id = 0;
        for (Object input : inputs) {
            int year = Integer.parseInt(input.toString());
            if (year == 0) {
                year = input.equals(0) || input.equals("0000") ? 0 : 2000;
            } else if (year < 100) {
                year += year <= 69 ? 2000 : 1900;
            }
            values.add("(?," + ++id + ",'new')");
            keys.add(year + "_" + id);
        }
        checkInsert(connection, "yr,id", null, values.toString(), keys.toString(), inputs.toArray());
    }

    private void checkInsert(
            Connection connection, String key, String seed, String values, String expectedKeys, Object... parameters)
            throws SQLException {
        checkStatement(
                connection,
                key,
                seed,
                expectedKeys,
                (proxy, table) -> execute(proxy, "INSERT INTO " + table + " VALUES " + values, parameters));
    }

    private void execute(ConnectionProxy proxy, String sql, Object... parameters) throws SQLException {
        if (parameters.length == 0) {
            try (Statement st = proxy.createStatement()) {
                st.executeUpdate(sql);
            }
        } else {
            try (PreparedStatement ps = proxy.prepareStatement(sql)) {
                for (int i = 0; i < parameters.length; i++) {
                    ps.setObject(i + 1, parameters[i]);
                }
                ps.executeUpdate();
            }
        }
    }

    @FunctionalInterface
    private interface Operation {
        void execute(ConnectionProxy proxy, String table) throws SQLException;
    }

    private void checkStatement(
            Connection connection, String key, String seed, String expectedKeys, Operation operation)
            throws SQLException {
        checkStatement(connection, key, seed, expectedKeys, false, operation);
    }

    private void checkStatement(
            Connection connection,
            String key,
            String seed,
            String expectedKeys,
            boolean autoIncrement,
            Operation operation)
            throws SQLException {
        String table = "year_test_" + UUID.randomUUID().toString().replace("-", "");
        ConnectionProxy proxy = new ConnectionProxy(dataSource, connection);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table + " (yr YEAR, id SMALLINT"
                    + (autoIncrement ? " AUTO_INCREMENT" : "")
                    + ", note VARCHAR(10) DEFAULT 'old', PRIMARY KEY (" + key + ")) ENGINE=InnoDB"
                    + (autoIncrement ? " AUTO_INCREMENT=37" : ""));
            try {
                if (autoIncrement) {
                    statement.execute("SET SESSION sql_mode='NO_AUTO_VALUE_ON_ZERO'");
                    try {
                        statement.executeUpdate("INSERT INTO " + table + " (yr,id) VALUES " + seed);
                    } finally {
                        statement.execute("SET SESSION sql_mode=DEFAULT");
                    }
                    assertThat(readRows(statement, table)).containsExactly("2024:0:old");
                } else if (seed != null) {
                    statement.executeUpdate("INSERT INTO " + table + " (yr,id) VALUES " + seed);
                }
                connection.commit();
                List<String> before = readRows(statement, table);
                RootContext.bind("127.0.0.1:8091:123");
                try {
                    operation.execute(proxy, table);
                } finally {
                    RootContext.unbind();
                }
                // Commit the physical changes so only Seata's undo can restore the original rows.
                connection.commit();
                List<String> after = readRows(statement, table);
                List<SQLUndoLog> logs = proxy.getContext().getUndoItems();
                assertThat(logs).isNotEmpty();
                List<String> beforeImages = new ArrayList<>();
                List<String> afterImages = new ArrayList<>();
                for (SQLUndoLog log : logs) {
                    beforeImages.addAll(imageRows(log.getBeforeImage()));
                    afterImages.addAll(imageRows(log.getAfterImage()));
                }
                // A stale key can select an unrelated row while still returning the expected row count.
                List<String> removed = new ArrayList<>(before);
                removed.removeAll(after);
                after.removeAll(before);
                assertThat(beforeImages).containsExactlyInAnyOrderElementsOf(removed);
                assertThat(afterImages).containsExactlyInAnyOrderElementsOf(after);
                String locks = proxy.getContext().buildLockKeys();
                assertThat(locks).startsWith(table + ":");
                assertThat(locks.substring(table.length() + 1).split(","))
                        .containsExactlyInAnyOrder(expectedKeys.split(","));

                for (int i = logs.size() - 1; i >= 0; i--) {
                    UndoExecutorFactory.getUndoExecutor("mysql", logs.get(i)).executeOn(proxy);
                }
                connection.commit();
                assertThat(readRows(statement, table)).containsExactlyInAnyOrderElementsOf(before);
            } finally {
                statement.execute("DROP TABLE " + table);
            }
        }
    }

    private List<String> imageRows(TableRecords image) {
        List<String> rows = new ArrayList<>();
        for (Row row : image.getRows()) {
            Map<String, Object> fields =
                    row.getFields().stream().collect(Collectors.toMap(Field::getName, Field::getValue));
            rows.add(fields.get("yr") + ":" + fields.get("id") + ":" + fields.get("note"));
        }
        return rows;
    }

    private List<String> readRows(Statement statement, String table) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery("SELECT yr + 0, id, note FROM " + table)) {
            while (rs.next()) {
                rows.add(rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getString(3));
            }
        }
        return rows;
    }
}
