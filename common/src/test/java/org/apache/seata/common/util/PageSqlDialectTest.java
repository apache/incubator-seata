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
package org.apache.seata.common.util;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.common.loader.EnhancedServiceNotFoundException;
import org.apache.seata.common.loader.LoadLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class PageSqlDialectTest {

    private static final String SOURCE = "SELECT id FROM events WHERE tenant = ?";

    @Test
    public void routesAllSqlToTheNamedDialect() {
        assertAll(
                () -> assertEquals(SOURCE + " LIMIT 6, 3", PageUtil.pageSql(SOURCE, "Custom", 3, 3)),
                () -> assertEquals("SELECT COUNT(*) FROM (" + SOURCE + ") src", PageUtil.countSql(SOURCE, "custom")),
                () -> assertEquals(
                        " and FLOOR(candidate_time / 1000) >= ? ",
                        PageUtil.getTimeStartSql("CUSTOM", "candidate_time")),
                () -> assertEquals(
                        " and FLOOR(candidate_time / 1000) <= ? ", PageUtil.getTimeEndSql("custom", "candidate_time")),
                () -> assertEquals(
                        " and DATEDIFF('SECOND', DATE '1970-01-01', candidate_date) >= ? ",
                        PageUtil.getDateTimeStartSql("custom", "candidate_date")),
                () -> assertEquals(
                        " and DATEDIFF('SECOND', DATE '1970-01-01', candidate_date) <= ? ",
                        PageUtil.getDateTimeEndSql("Custom", "candidate_date")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void countsAndPagesTheSameFilteredRows(boolean dateTime) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events(id INT, tenant INT, ts BIGINT, dt TIMESTAMP)");
            statement.execute("INSERT INTO events SELECT x, 1, x * 1000 + 999, "
                    + "DATEADD('SECOND', x, DATE '1970-01-01') FROM SYSTEM_RANGE(9, 14)");
            statement.execute("INSERT INTO events VALUES(15, 2, 11000, TIMESTAMP '1970-01-01 00:00:11')");
            String start =
                    dateTime ? PageUtil.getDateTimeStartSql("custom", "dt") : PageUtil.getTimeStartSql("custom", "ts");
            String end = dateTime ? PageUtil.getDateTimeEndSql("custom", "dt") : PageUtil.getTimeEndSql("custom", "ts");
            // The console replaces the first conjunction when time is the only filter.
            String source = "SELECT id FROM events";
            assertEquals(
                    Collections.singletonList(14), query(connection, source + start.replaceFirst("and", "where"), 14L));
            assertEquals(
                    Collections.singletonList(9), query(connection, source + end.replaceFirst("and", "where"), 9L));

            String sql = SOURCE + start + end + " ORDER BY id";
            Object[] parameters = {1, 10L, 13L};
            assertEquals(Collections.singletonList(4), query(connection, PageUtil.countSql(sql, "custom"), parameters));
            assertEquals(Arrays.asList(10, 11), query(connection, PageUtil.pageSql(sql, "custom", 1, 2), parameters));
            assertEquals(Arrays.asList(12, 13), query(connection, PageUtil.pageSql(sql, "custom", 2, 2), parameters));
            assertEquals(Collections.emptyList(), query(connection, PageUtil.pageSql(sql, "custom", 3, 2), parameters));
        }
    }

    private List<Integer> query(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            PageUtil.setObject(statement, Arrays.asList(parameters));
            try (ResultSet rows = statement.executeQuery()) {
                List<Integer> values = new ArrayList<>();
                while (rows.next()) {
                    values.add(rows.getInt(1));
                }
                return values;
            }
        }
    }

    @Test
    public void builtInSqlTakesPrecedence() {
        assertEquals(SOURCE + " limit 2 offset 0", PageUtil.pageSql(SOURCE, "mysql", 1, 2));
        assertEquals("SELECT count(1) FROM events WHERE tenant = ?", PageUtil.countSql(SOURCE, "mysql"));
        assertEquals(" and FLOOR(ts/1000) >= ? ", PageUtil.getTimeStartSql("MySQL", "ts"));
        assertEquals(" and FLOOR(ts/1000) <= ? ", PageUtil.getTimeEndSql("MySQL", "ts"));
        assertEquals(" and UNIX_TIMESTAMP(dt) >= ? ", PageUtil.getDateTimeStartSql("MySQL", "dt"));
        assertEquals(" and UNIX_TIMESTAMP(dt) <= ? ", PageUtil.getDateTimeEndSql("MySQL", "dt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unknown", "H2"})
    public void keepsUnsupportedTypeErrors(String type) {
        String pageError = "PageUtil not support this dbType:" + type;
        String timeError = "The DB type :" + type + " is not supported yet";
        String dateTimeError = "Unsupported DB type: " + type;
        assertEquals(
                pageError,
                assertThrows(NotSupportYetException.class, () -> PageUtil.pageSql(SOURCE, type, 1, 2))
                        .getMessage());
        assertEquals(
                pageError,
                assertThrows(NotSupportYetException.class, () -> PageUtil.countSql(SOURCE, type))
                        .getMessage());
        assertEquals(
                timeError,
                assertThrows(IllegalArgumentException.class, () -> PageUtil.getTimeStartSql(type, "ts"))
                        .getMessage());
        assertEquals(
                timeError,
                assertThrows(IllegalArgumentException.class, () -> PageUtil.getTimeEndSql(type, "ts"))
                        .getMessage());
        assertEquals(
                dateTimeError,
                assertThrows(IllegalArgumentException.class, () -> PageUtil.getDateTimeStartSql(type, "dt"))
                        .getMessage());
        assertEquals(
                dateTimeError,
                assertThrows(IllegalArgumentException.class, () -> PageUtil.getDateTimeEndSql(type, "dt"))
                        .getMessage());
    }

    @Test
    public void propagatesProviderErrors() {
        EnhancedServiceNotFoundException initialization =
                assertThrows(EnhancedServiceNotFoundException.class, () -> PageUtil.countSql(SOURCE, "broken"));
        assertSame(BrokenDialect.FAILURE, ExceptionUtils.getRootCause(initialization));
        EnhancedServiceNotFoundException execution =
                assertThrows(EnhancedServiceNotFoundException.class, () -> PageUtil.countSql(SOURCE, "failing"));
        assertSame(FailingDialect.FAILURE, execution);
    }

    @LoadLevel(name = "custom")
    public static class CustomDialect implements PageSqlDialect {
        @Override
        public String pageSql(String sourceSql, int pageNum, int pageSize) {
            return sourceSql + " LIMIT " + (pageNum - 1) * pageSize + ", " + pageSize;
        }

        @Override
        public String countSql(String sourceSql) {
            return "SELECT COUNT(*) FROM (" + sourceSql + ") src";
        }

        @Override
        public String getTimeStartPredicate(String timeColumnName) {
            return "  FLOOR(" + timeColumnName + " / 1000) >= ?   ";
        }

        @Override
        public String getTimeEndPredicate(String timeColumnName) {
            return "  FLOOR(" + timeColumnName + " / 1000) <= ?   ";
        }

        @Override
        public String getDateTimeStartPredicate(String timeColumnName) {
            return "  DATEDIFF('SECOND', DATE '1970-01-01', " + timeColumnName + ") >= ?   ";
        }

        @Override
        public String getDateTimeEndPredicate(String timeColumnName) {
            return "  DATEDIFF('SECOND', DATE '1970-01-01', " + timeColumnName + ") <= ?   ";
        }
    }

    @LoadLevel(name = "broken")
    public static class BrokenDialect extends CustomDialect {
        private static final IllegalStateException FAILURE = new IllegalStateException("Cannot create dialect");

        public BrokenDialect() {
            throw FAILURE;
        }
    }

    @LoadLevel(name = "failing")
    public static class FailingDialect extends CustomDialect {
        private static final EnhancedServiceNotFoundException FAILURE =
                new EnhancedServiceNotFoundException("Missing dependency");

        @Override
        public String countSql(String sourceSql) {
            throw FAILURE;
        }
    }

    @LoadLevel(name = "mysql")
    public static class MySqlDialect extends CustomDialect {}
}
