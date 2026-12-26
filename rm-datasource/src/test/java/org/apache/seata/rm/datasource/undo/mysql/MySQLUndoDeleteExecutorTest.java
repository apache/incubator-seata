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
package org.apache.seata.rm.datasource.undo.mysql;

import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.BaseExecutorTest;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class MySQLUndoDeleteExecutorTest extends BaseExecutorTest {

    private static MySQLUndoDeleteExecutor executor;

    @BeforeAll
    public static void init() {
        TableMeta tableMeta = Mockito.mock(TableMeta.class);
        Mockito.when(tableMeta.getPrimaryKeyOnlyName()).thenReturn(Arrays.asList(new String[] {"id"}));
        Mockito.when(tableMeta.getTableName()).thenReturn("table_name");

        TableRecords beforeImage = new TableRecords();
        beforeImage.setTableName("table_name");
        beforeImage.setTableMeta(tableMeta);
        List<Row> beforeRows = new ArrayList<>();
        Row row0 = new Row();
        addField(row0, "id", 1, "12345");
        addField(row0, "age", 1, "1");
        beforeRows.add(row0);
        Row row1 = new Row();
        addField(row1, "id", 1, "12346");
        addField(row1, "age", 1, "1");
        beforeRows.add(row1);
        beforeImage.setRows(beforeRows);

        TableRecords afterImage = new TableRecords();
        afterImage.setTableName("table_name");
        afterImage.setTableMeta(tableMeta);
        List<Row> afterRows = new ArrayList<>();
        Row row2 = new Row();
        addField(row2, "id", 1, "12345");
        addField(row2, "age", 1, "2");
        afterRows.add(row2);
        Row row3 = new Row();
        addField(row3, "id", 1, "12346");
        addField(row3, "age", 1, "2");
        afterRows.add(row3);
        afterImage.setRows(afterRows);

        SQLUndoLog sqlUndoLog = new SQLUndoLog();
        sqlUndoLog.setSqlType(SQLType.UPDATE);
        sqlUndoLog.setTableMeta(tableMeta);
        sqlUndoLog.setTableName("table_name");
        sqlUndoLog.setBeforeImage(beforeImage);
        sqlUndoLog.setAfterImage(afterImage);

        executor = new MySQLUndoDeleteExecutor(sqlUndoLog);
    }

    @Test
    public void buildUndoSQL() {
        String sql = executor.buildUndoSQL().toLowerCase();
        Assertions.assertNotNull(sql);
        Assertions.assertTrue(sql.contains("insert"));
        Assertions.assertTrue(sql.contains("id"));
    }

    @Test
    public void undoDeleteSkipsGeneratedColumnsAndRestoresAutoIncrementKeys() throws SQLException {
        TableMeta meta = Mockito.mock(TableMeta.class);
        Mockito.when(meta.getPrimaryKeyOnlyName()).thenReturn(Collections.singletonList("id"));
        ColumnMeta id = new ColumnMeta();
        id.setIsAutoincrement("YES");
        Mockito.when(meta.getColumnMeta("id")).thenReturn(id);
        ColumnMeta generated = new ColumnMeta();
        generated.setGenerated(true);
        Mockito.when(meta.getColumnMeta("amount")).thenReturn(generated);
        ColumnMeta quantity = new ColumnMeta();
        quantity.setColumnDef("(1 + 1)");
        Mockito.when(meta.getColumnMeta("quantity")).thenReturn(quantity);

        TableRecords before = new TableRecords(meta);
        for (int i = 1; i <= 2; i++) {
            Row row = new Row();
            addField(row, "id", Types.INTEGER, i);
            addField(row, "price", Types.INTEGER, 10 * i);
            addField(row, "amount", Types.INTEGER, 20 * i);
            addField(row, "quantity", Types.INTEGER, 2);
            before.getRows().add(row);
        }
        SQLUndoLog log = new SQLUndoLog();
        log.setSqlType(SQLType.DELETE);
        log.setTableName("orders");
        log.setBeforeImage(before);
        MySQLUndoDeleteExecutor undo = new MySQLUndoDeleteExecutor(log) {
            @Override
            protected boolean dataValidationAndGoOn(ConnectionProxy conn) {
                return true;
            }
        };
        ConnectionProxy proxy = Mockito.mock(ConnectionProxy.class);
        Connection connection = Mockito.mock(Connection.class);
        PreparedStatement statement = Mockito.mock(PreparedStatement.class);
        Mockito.when(proxy.getTargetConnection()).thenReturn(connection);
        Mockito.when(proxy.getDbType()).thenReturn(JdbcConstants.MYSQL);
        Mockito.when(connection.prepareStatement(Mockito.anyString())).thenReturn(statement);

        undo.executeOn(proxy);

        Mockito.verify(connection).prepareStatement("INSERT INTO orders (price, quantity, id) VALUES (?, ?, ?)");
        InOrder bindings = Mockito.inOrder(statement);
        for (int i = 1; i <= 2; i++) {
            bindings.verify(statement).setObject(1, 10 * i, Types.INTEGER);
            bindings.verify(statement).setObject(2, 2, Types.INTEGER);
            bindings.verify(statement).setObject(3, i, Types.INTEGER);
            bindings.verify(statement).executeUpdate();
            Assertions.assertEquals(4, before.getRows().get(i - 1).getFields().size());
        }
        bindings.verify(statement).close();
        Mockito.verifyNoMoreInteractions(statement);
    }

    @Test
    public void getUndoRows() {
        Assertions.assertEquals(executor.getUndoRows(), executor.getSqlUndoLog().getBeforeImage());
    }
}
