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
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.mysql.MySQLUndoInsertExecutor;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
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
    void insertAndUndo(boolean yearIsDateType, boolean useServerPrepStmts) throws SQLException {
        String url = System.getenv("SEATA_MYSQL_TEST_URL") + "?yearIsDateType=" + yearIsDateType
                + "&useServerPrepStmts=" + useServerPrepStmts;
        when(dataSource.getDbType()).thenReturn("mysql");
        when(dataSource.getResourceId()).thenReturn(url);
        try (Connection connection = DriverManager.getConnection(
                url, System.getenv("SEATA_MYSQL_TEST_USER"), System.getenv("SEATA_MYSQL_TEST_PASSWORD"))) {
            connection.setAutoCommit(false);
            assertAll(
                    () -> checkInsert(connection, "yr", "(0,10)", "('0',30)", "2000"),
                    () -> checkInsert(connection, "yr", null, "('0',30)", "2000"),
                    () -> checkInsert(connection, "yr", "(2000,10)", "(0,30)", "0"),
                    () -> checkInsert(connection, "yr", null, "(24,30),(2025,40)", "2024,2025"),
                    () -> checkInsert(connection, "yr", "(0,10)", "(?,30)", "2000", "0"),
                    () -> checkInsert(connection, "yr", null, "(?,30),(?,40)", "2024,2025", 24, 2025),
                    () -> checkInsert(connection, "yr", null, "('69',30),(70,40)", "2069,1970"),
                    () -> checkInsert(
                            connection,
                            "yr,id",
                            "(0,24)",
                            "(?,24),(?,25),(?,26),(?,27),(?,28)",
                            "2000_24,0_25,0_26,1999_27,2025_28",
                            "00",
                            "0000",
                            0,
                            "99",
                            "2025"));
        }
    }

    private void checkInsert(
            Connection connection, String key, String seed, String values, String expectedKeys, Object... parameters)
            throws SQLException {
        String table = "year_test_" + UUID.randomUUID().toString().replace("-", "");
        String insert = "INSERT INTO " + table + (values.contains(",(") ? " (yr,id)" : "") + " VALUES ";
        ConnectionProxy proxy = new ConnectionProxy(dataSource, connection);
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE " + table + " (yr YEAR, id SMALLINT, PRIMARY KEY (" + key + ")) ENGINE=InnoDB");
            try {
                if (seed != null) {
                    statement.executeUpdate(insert + seed);
                }
                connection.commit();
                List<String> before = readRows(statement, table);
                RootContext.bind("127.0.0.1:8091:123");
                try {
                    if (parameters.length == 0) {
                        try (Statement st = proxy.createStatement()) {
                            st.executeUpdate(insert + values);
                        }
                    } else {
                        try (PreparedStatement ps = proxy.prepareStatement(insert + values)) {
                            for (int i = 0; i < parameters.length; i++) {
                                ps.setObject(i + 1, parameters[i]);
                            }
                            ps.executeUpdate();
                        }
                    }
                } finally {
                    RootContext.unbind();
                }
                // Commit the physical insert so only Seata's undo can restore the original rows.
                connection.commit();
                List<String> inserted = readRows(statement, table);
                assertThat(inserted).containsAll(before);
                inserted.removeAll(before);
                assertThat(proxy.getContext().getUndoItems()).hasSize(1);
                SQLUndoLog undo = proxy.getContext().getUndoItems().get(0);
                List<String> image = new ArrayList<>();
                for (Row row : undo.getAfterImage().getRows()) {
                    Map<String, Object> fields =
                            row.getFields().stream().collect(Collectors.toMap(Field::getName, Field::getValue));
                    image.add(fields.get("yr") + ":" + fields.get("id"));
                }
                assertThat(image).containsExactlyInAnyOrderElementsOf(inserted);
                String locks = proxy.getContext().buildLockKeys();
                assertThat(locks).startsWith(table + ":");
                assertThat(locks.substring(table.length() + 1).split(","))
                        .containsExactlyInAnyOrder(expectedKeys.split(","));

                new MySQLUndoInsertExecutor(undo).executeOn(proxy);
                connection.commit();
                assertThat(readRows(statement, table)).containsExactlyInAnyOrderElementsOf(before);
            } finally {
                statement.execute("DROP TABLE " + table);
            }
        }
    }

    private List<String> readRows(Statement statement, String table) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery("SELECT yr + 0, id FROM " + table)) {
            while (rs.next()) {
                rows.add(rs.getInt(1) + ":" + rs.getInt(2));
            }
        }
        return rows;
    }
}
