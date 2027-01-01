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

import org.apache.seata.core.context.RootContext;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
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
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PreparedStatementAtLifecycleTest {
    private static final String SQL = "UPDATE accounts SET amount = ? WHERE id = ? LIMIT ?";

    @Test
    void repeatedExecutionCapturesOnlyCurrentRows() throws Exception {
        verifyCurrentRows(false);
    }

    @Test
    void clearBatchPreservesPreparedSqlForAtUpdate() throws Exception {
        verifyCurrentRows(true);
    }

    private void verifyCurrentRows(boolean clearBatch) throws Exception {
        DataSourceProxy source = mock(DataSourceProxy.class);
        when(source.getDbType()).thenReturn("mysql");
        when(source.getResourceId()).thenReturn("accounts");
        TableMetaCache cache = mock(TableMetaCache.class);
        List<String> imageSql = new ArrayList<>();
        List<PreparedStatement> imageStatements = new ArrayList<>();
        try (Connection physical =
                        DriverManager.getConnection("jdbc:h2:mem:at_lifecycle;MODE=MySQL;DATABASE_TO_UPPER=FALSE");
                MockedStatic<TableMetaCacheFactory> caches = mockStatic(TableMetaCacheFactory.class)) {
            try (Statement setup = physical.createStatement()) {
                setup.execute("CREATE TABLE accounts (id INT PRIMARY KEY, amount INT)");
                setup.execute("INSERT INTO accounts VALUES (1, 100), (2, 200)");
            }
            physical.setAutoCommit(false);
            Connection target = mock(Connection.class, delegatesTo(physical));
            doAnswer(call -> {
                        String sql = call.getArgument(0);
                        PreparedStatement statement =
                                mock(PreparedStatement.class, delegatesTo(physical.prepareStatement(sql)));
                        if (sql.endsWith("FOR UPDATE")) {
                            imageSql.add(sql);
                            imageStatements.add(statement);
                        }
                        doReturn(target).when(statement).getConnection();
                        return statement;
                    })
                    .when(target)
                    .prepareStatement(anyString());
            caches.when(() -> TableMetaCacheFactory.getTableMetaCache("mysql")).thenReturn(cache);
            when(cache.getTableMeta(target, "accounts", "accounts")).thenReturn(tableMeta());
            ConnectionProxy connection = new ConnectionProxy(source, target);
            RootContext.bind("at-lifecycle");
            try (PreparedStatement statement = connection.prepareStatement(SQL)) {
                statement.setInt(1, 110);
                statement.setInt(2, 1);
                statement.setInt(3, 1);
                assertEquals(1, statement.executeUpdate());
                if (clearBatch) {
                    statement.addBatch();
                    statement.clearBatch();
                }
                statement.setInt(1, 220);
                statement.setInt(2, 2);
                assertEquals(1, statement.executeUpdate());

                assertEquals(2, imageSql.size());
                assertEquals(imageSql.get(0), imageSql.get(1));
                assertTrue(imageSql.get(1).endsWith("WHERE id = ? LIMIT ? FOR UPDATE"), imageSql.get(1));
                verify(imageStatements.get(0)).setObject(1, 1);
                verify(imageStatements.get(0)).setObject(2, 1);
                verify(imageStatements.get(1)).setObject(1, 2);
                verify(imageStatements.get(1)).setObject(2, 1);
                for (PreparedStatement image : imageStatements) {
                    verify(image, times(2)).setObject(anyInt(), any());
                }
                List<SQLUndoLog> undoItems = connection.getContext().getUndoItems();
                assertEquals(2, undoItems.size());
                for (int i = 0; i < undoItems.size(); i++) {
                    assertEquals(1, undoItems.get(i).getBeforeImage().size());
                    assertEquals(
                            i + 1,
                            undoItems
                                    .get(i)
                                    .getBeforeImage()
                                    .getRows()
                                    .get(0)
                                    .primaryKeys()
                                    .get(0)
                                    .getValue());
                    assertEquals(
                            (i + 1) * 100,
                            amount(undoItems
                                    .get(i)
                                    .getBeforeImage()
                                    .getRows()
                                    .get(0)
                                    .getFields()));
                    assertEquals(
                            (i + 1) * 110,
                            amount(undoItems
                                    .get(i)
                                    .getAfterImage()
                                    .getRows()
                                    .get(0)
                                    .getFields()));
                }
                assertEquals(
                        new HashSet<>(Arrays.asList("accounts:1", "accounts:2")),
                        new HashSet<>(Arrays.asList(
                                connection.getContext().buildLockKeys().split(";"))));
            } finally {
                RootContext.unbind();
                physical.rollback();
            }
        }
    }

    private static Object amount(List<Field> fields) {
        return fields.stream()
                .filter(field -> "amount".equals(field.getName()))
                .findFirst()
                .get()
                .getValue();
    }

    private static TableMeta tableMeta() {
        TableMeta meta = new TableMeta();
        meta.setTableName("accounts");
        for (String name : new String[] {"id", "amount"}) {
            ColumnMeta column = new ColumnMeta();
            column.setColumnName(name);
            column.setDataType(Types.INTEGER);
            meta.getAllColumns().put(name, column);
        }
        IndexMeta primary = new IndexMeta();
        primary.setIndextype(IndexType.PRIMARY);
        primary.setValues(Collections.singletonList(meta.getColumnMeta("id")));
        meta.getAllIndexes().put("PRIMARY", primary);
        return meta;
    }
}
