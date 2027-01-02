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

import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.BranchUndoLog;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.UndoExecutorFactory;
import org.apache.seata.rm.datasource.undo.UndoLogParser;
import org.apache.seata.rm.datasource.undo.UndoLogParserFactory;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class LegacyUpdateImageTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void postgresqlSingleAndMultiUpdatePreserveLegacyImages(boolean multi) throws Exception {
        String oldXid = RootContext.unbind();
        BranchType oldType = RootContext.unbindBranchType();
        try (Connection raw =
                        DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL", "sa", "");
                Statement sql = raw.createStatement();
                MockedStatic<TableMetaCacheFactory> factory = mockStatic(TableMetaCacheFactory.class)) {
            sql.execute("CREATE TABLE inventory (id INT PRIMARY KEY, quantity INT, price INT)");
            sql.executeUpdate("INSERT INTO inventory VALUES (1, 10, 20), (2, 30, 40)");
            raw.setAutoCommit(false);

            TableMeta meta = metadata();
            DataSourceProxy dataSource = mock(DataSourceProxy.class);
            when(dataSource.getDbType()).thenReturn(JdbcConstants.POSTGRESQL);
            when(dataSource.getResourceId()).thenReturn("legacy-update");
            TableMetaCache cache = mock(TableMetaCache.class);
            factory.when(() -> TableMetaCacheFactory.getTableMetaCache(JdbcConstants.POSTGRESQL))
                    .thenReturn(cache);
            when(cache.getTableMeta(eq(raw), anyString(), eq("legacy-update"))).thenReturn(meta);
            ConnectionProxy proxy = new ConnectionProxy(dataSource, raw);

            RootContext.bind("127.0.0.1:8091:8475");
            RootContext.bindBranchType(BranchType.AT);
            String update = "UPDATE inventory SET quantity = 11 WHERE id = 1";
            if (multi) {
                update += ";UPDATE inventory SET price = 41 WHERE id = 2";
            }
            try (Statement statement = proxy.createStatement()) {
                statement.executeUpdate(update);
            }
            List<SQLUndoLog> logs = proxy.getContext().getUndoItems();
            assertEquals(1, logs.size());
            BranchUndoLog branch = new BranchUndoLog();
            branch.setXid(RootContext.getXID());
            branch.setBranchId(1L);
            branch.setSqlUndoLogs(logs);
            UndoLogParser parser = UndoLogParserFactory.getInstance();
            SQLUndoLog log =
                    parser.decode(parser.encode(branch)).getSqlUndoLogs().get(0);
            log.setTableMeta(meta);
            assertEquals(multi ? 2 : 1, log.getBeforeImage().size());
            assertEquals(multi ? 2 : 1, log.getAfterImage().size());
            assertImageValue(log.getBeforeImage(), 1, "QUANTITY", 10);
            assertImageValue(log.getAfterImage(), 1, "QUANTITY", 11);
            if (multi) {
                assertImageValue(log.getBeforeImage(), 2, "PRICE", 40);
                assertImageValue(log.getAfterImage(), 2, "PRICE", 41);
                assertImageValue(log.getBeforeImage(), 2, "QUANTITY", 30);
                assertImageValue(log.getAfterImage(), 2, "QUANTITY", 30);
            }

            raw.commit();
            assertRows(sql, 11, multi ? 41 : 40);
            UndoExecutorFactory.getUndoExecutor(JdbcConstants.POSTGRESQL, log).executeOn(proxy);
            raw.commit();
            assertRows(sql, 10, 40);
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

    private TableMeta metadata() {
        TableMeta meta = new TableMeta();
        meta.setTableName("inventory");
        meta.setOriginalTableName("inventory");
        for (String name : Arrays.asList("ID", "QUANTITY", "PRICE")) {
            ColumnMeta column = new ColumnMeta();
            column.setColumnName(name);
            column.setDataType(Types.INTEGER);
            meta.getAllColumns().put(name, column);
        }
        IndexMeta primary = new IndexMeta();
        primary.setIndextype(IndexType.PRIMARY);
        primary.setValues(Collections.singletonList(meta.getColumnMeta("ID")));
        meta.getAllIndexes().put("PRIMARY", primary);
        return meta;
    }

    private void assertRows(Statement statement, int firstQuantity, int secondPrice) throws Exception {
        try (ResultSet rows = statement.executeQuery("SELECT id, quantity, price FROM inventory ORDER BY id")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
            assertEquals(firstQuantity, rows.getInt(2));
            assertEquals(20, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1));
            assertEquals(30, rows.getInt(2));
            assertEquals(secondPrice, rows.getInt(3));
            assertFalse(rows.next());
        }
    }

    private void assertImageValue(TableRecords image, int id, String column, int value) {
        assertTrue(
                image.getRows().stream()
                        .anyMatch(row -> row.getFields().stream()
                                        .anyMatch(field -> "ID".equalsIgnoreCase(field.getName())
                                                && Integer.valueOf(id).equals(field.getValue()))
                                && row.getFields().stream()
                                        .anyMatch(field -> column.equalsIgnoreCase(field.getName())
                                                && Integer.valueOf(value).equals(field.getValue()))),
                column + " should equal " + value + " in the image for row " + id);
    }
}
