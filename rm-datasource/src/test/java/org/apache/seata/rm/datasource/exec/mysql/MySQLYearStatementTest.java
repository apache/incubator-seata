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
import org.apache.seata.core.context.RootContext;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.PreparedStatementProxy;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class MySQLYearStatementTest {
    private Connection db;
    private Statement setup;
    private ConnectionProxy proxy;
    private StatementProxy<?> statement;
    private MockedStatic<TableMetaCacheFactory> caches;
    private final TableMeta table = MySQLYearPrimaryKeyTest.yearTable();
    private final ColumnMeta v = new ColumnMeta();

    @BeforeEach
    void open() throws SQLException {
        db = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL;DATABASE_TO_UPPER=false");
        setup = db.createStatement();
        setup.execute("CREATE TABLE yy (yr SMALLINT PRIMARY KEY, v INT)");
        db.setAutoCommit(false);
        DataSourceProxy source = mock(DataSourceProxy.class);
        when(source.getDbType()).thenReturn("mysql");
        proxy = new ConnectionProxy(source, db);
        statement = (StatementProxy<?>) proxy.createStatement();
        caches = mockStatic(TableMetaCacheFactory.class);
        TableMetaCache cache = mock(TableMetaCache.class);
        caches.when(() -> TableMetaCacheFactory.getTableMetaCache("mysql")).thenReturn(cache);
        v.setDataType(Types.INTEGER);
        v.setColumnName("v");
        table.getAllColumns().put("v", v);
        when(cache.getTableMeta(db, "yy", null)).thenReturn(table);
    }

    @AfterEach
    void close() throws SQLException {
        caches.close();
        db.close();
    }

    @Test
    void retainsThePreviousStatementAndItsUndoOnFailedLookup() throws Throwable {
        execute("INSERT INTO yy VALUES (2024,10)", "INSERT INTO yy VALUES (2024,10)");
        // Same number of rows, but the requested key belongs to an earlier statement.
        assertThrows(
                SQLException.class, () -> execute("INSERT INTO yy VALUES (24,30)", "INSERT INTO yy VALUES (2025,30)"));
        assertThat(proxy.getContext().buildLockKeys()).isEqualTo("yy:2024");
        assertThat(proxy.getContext().getUndoItems()).hasSize(1);
        assertThat(setup.executeQuery("SELECT * FROM yy WHERE yr=2025").next()).isFalse();
        assertThat(setup.executeQuery("SELECT * FROM yy WHERE yr=2024 AND v=10").next())
                .isTrue();

        proxy.getContext().reset();
        // An ordinary SMALLINT key must retain its original value.
        table.getColumnMeta("yr").setDataTypeName("SMALLINT");
        execute("INSERT INTO yy VALUES (24,40)", "INSERT INTO yy VALUES (24,40)");
        assertThat(proxy.getContext().buildLockKeys()).isEqualTo("yy:24");
        table.getColumnMeta("yr").setDataTypeName("YEAR");
    }

    @Test
    void distinguishesRedirectedAndMixedUpserts() throws Throwable {
        setup.executeUpdate("INSERT INTO yy VALUES (2024,10)");
        String upsert = "INSERT INTO yy VALUES (24,30),(25,40) ON DUPLICATE KEY UPDATE v=30";
        IndexMeta index = new IndexMeta();
        index.setIndextype(IndexType.UNIQUE);
        table.getAllIndexes().put("v_index", index);
        assertThrows(NotSupportYetException.class, () -> execute(upsert, "invalid"));
        index.setNonUnique(true);
        index.setIndextype(IndexType.NORMAL);
        assertThrows(
                NotSupportYetException.class,
                () -> execute("INSERT INTO yy VALUES (24,30) ON DUPLICATE KEY UPDATE `YR`=30", "invalid"));
        assertThrows(SQLException.class, () -> execute(upsert, "UPDATE yy SET v=30"));
        assertThat(setup.executeQuery("SELECT * FROM yy WHERE v=10").next()).isTrue();
        assertThat(proxy.getContext().getUndoItems()).isEmpty();
        // A redirected upsert leaves 2024 unchanged and writes a different row instead.
        assertThrows(
                SQLException.class,
                () -> execute(
                        "INSERT INTO yy VALUES (24,30) ON DUPLICATE KEY UPDATE v=30",
                        "INSERT INTO yy VALUES (2025,30)"));
        assertThat(setup.executeQuery("SELECT * FROM yy WHERE yr=2025").next()).isFalse();
        execute("INSERT INTO yy VALUES (24,10) ON DUPLICATE KEY UPDATE v=10", "UPDATE yy SET v=10 WHERE 1=0");
        assertThat(proxy.getContext().getUndoItems()).isEmpty();
        MySQLInsertOnDuplicateUpdateExecutor mixed = new MySQLInsertOnDuplicateUpdateExecutor(
                statement,
                (s, args) -> {
                    s.executeUpdate("MERGE INTO yy KEY(yr) VALUES (2024,30),(2025,40)");
                    return 3; // MySQL counts an insert once and a changed duplicate twice.
                },
                SQLVisitorFactory.get(upsert, "mysql").get(0));
        mixed.doExecute();
        assertThat(proxy.getContext().getUndoItems())
                .extracting("sqlType")
                .containsExactly(SQLType.UPDATE, SQLType.INSERT);
    }

    @Test
    void rejectsIncompleteAndAmbiguousCompositeKeys() throws Throwable {
        table.getAllIndexes().get("PRIMARY").setValues(Arrays.asList(table.getColumnMeta("yr"), v));
        assertThrows(NotSupportYetException.class, () -> execute("INSERT INTO yy (yr) VALUES (24)", "invalid"));
        v.setIsAutoincrement("YES");
        assertThrows(NotSupportYetException.class, () -> execute("INSERT INTO yy VALUES (24,0),(25,0)", "invalid"));
        assertThrows(
                NotSupportYetException.class, () -> execute("INSERT INTO yy VALUES (24,NULL),(25,NULL)", "invalid"));
        assertThrows(
                NotSupportYetException.class,
                () -> execute("INSERT INTO yy VALUES (24,0) ON DUPLICATE KEY UPDATE other=30", "invalid"));
        execute("INSERT INTO yy VALUES (26,1)", "INSERT INTO yy VALUES (2026,1)");
    }

    @Test
    void retrievesSingleGeneratedKeysAndKeepsTheDriversResultReadable() throws Throwable {
        setup.execute("DROP TABLE yy");
        setup.execute("CREATE TABLE yy (yr SMALLINT, v INT AUTO_INCREMENT, PRIMARY KEY (v,yr))");
        table.getAllIndexes().get("PRIMARY").setValues(Arrays.asList(table.getColumnMeta("yr"), v));
        v.setIsAutoincrement("YES");
        String sql = "INSERT INTO yy (yr) VALUES (24)";
        MySQLInsertExecutor omitted = new MySQLInsertExecutor(
                statement,
                (s, args) -> s.executeUpdate("INSERT INTO yy (yr) VALUES (2024)", new String[] {"v"}),
                SQLVisitorFactory.get(sql, "mysql").get(0));
        omitted.doExecute();
        assertThat(proxy.getContext().buildLockKeys()).isEqualTo("yy:1_2024");
        try (ResultSet generated = statement.getGeneratedKeys()) {
            assertThat(generated.next()).isTrue();
            assertThat(generated.getInt(1)).isEqualTo(1);
        }
        proxy.getContext().reset();
        String second = "INSERT INTO yy VALUES (2025,?)";
        try (PreparedStatement target = db.prepareStatement(second, new String[] {"v"})) {
            PreparedStatementProxy ps = new PreparedStatementProxy(proxy, target, second);
            ps.setObject(1, null);
            MySQLInsertExecutor boundNull = new MySQLInsertExecutor(
                    ps,
                    (s, args) -> target.executeUpdate(),
                    SQLVisitorFactory.get(second, "mysql").get(0));
            boundNull.doExecute();
            assertThat(proxy.getContext().buildLockKeys()).isEqualTo("yy:2_2025");
        }
    }

    @Test
    void tracksEachSuccessfulBatchEntry() throws Throwable {
        String sql = "INSERT INTO yy VALUES (?,1)";
        try (PreparedStatement target = db.prepareStatement(sql)) {
            PreparedStatementProxy ps = new PreparedStatementProxy(proxy, target, sql);
            ps.setInt(1, 2024);
            ps.addBatch();
            ps.setInt(1, 2025);
            ps.addBatch();
            RootContext.bind("127.0.0.1:8091:123");
            try {
                assertThat(ps.executeBatch()).containsExactly(1, 1);
            } finally {
                RootContext.unbind();
            }
            assertThat(proxy.getContext().buildLockKeys()).isEqualTo("yy:2024,2025");
        }
    }

    private void execute(String sql, String actual) throws Throwable {
        SQLRecognizer recognizer = SQLVisitorFactory.get(sql, "mysql").get(0);
        MySQLInsertExecutor executor = recognizer.getSQLType() == SQLType.INSERT
                ? new MySQLInsertExecutor(statement, (s, args) -> s.execute(actual), recognizer)
                : new MySQLInsertOnDuplicateUpdateExecutor(statement, (s, args) -> s.execute(actual), recognizer);
        executor.doExecute();
    }
}
