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
import org.apache.seata.rm.datasource.sql.struct.KeyType;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.BaseExecutorTest;
import org.apache.seata.rm.datasource.undo.SQLUndoDirtyException;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class MySQLUndoUpdateExecutorTest extends BaseExecutorTest {

    private static MySQLUndoUpdateExecutor executor;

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

        executor = new MySQLUndoUpdateExecutor(sqlUndoLog);
    }

    @Test
    public void literalBacktickPrimaryKeyIsNotUnescaped() {
        TableMeta meta = Mockito.spy(new TableMeta());
        Mockito.doReturn(Arrays.asList("`", "id")).when(meta).getPrimaryKeyOnlyName();
        meta.getAllColumns().put("`", new ColumnMeta());
        TableRecords before = new TableRecords(meta);
        Row row = new Row();
        addField(row, "id", Types.INTEGER, 2);
        addField(row, "`", Types.INTEGER, 1).setKeyType(KeyType.PRIMARY_KEY);
        addField(row, "amount", Types.INTEGER, 3);
        before.add(row);
        SQLUndoLog log = new SQLUndoLog();
        log.setTableName("sku");
        log.setSqlType(SQLType.UPDATE);
        log.setBeforeImage(before);
        Assertions.assertEquals(
                "UPDATE sku SET `amount` = ? WHERE ```` = ? and `id` = ?",
                new MySQLUndoUpdateExecutor(log).buildUndoSQL().trim().replaceAll("\\s+", " "));
    }

    @ParameterizedTest
    @CsvSource({"id, `price`, false", "`id`, price, false", "`id`, `price`, true", "`id`, `price`, false"})
    public void missingLiteralColumnCannotBeRemappedToItsUnquotedNamesake(
            String keyName, String valueName, boolean duplicate) {
        TableMeta meta = Mockito.spy(new TableMeta());
        Mockito.doReturn(Collections.singletonList("id")).when(meta).getPrimaryKeyOnlyName();
        meta.setTableName("sku");
        ColumnMeta price = new ColumnMeta();
        price.setColumnName("price");
        meta.getAllColumns().put("price", price);
        ColumnMeta id = new ColumnMeta();
        id.setColumnName("id");
        meta.getAllColumns().put("id", id);
        TableRecords before = new TableRecords(meta);
        Row row = new Row();
        addField(row, keyName, Types.INTEGER, 1).setKeyType(KeyType.PRIMARY_KEY);
        addField(row, valueName, Types.INTEGER, 42);
        if (duplicate) {
            addField(row, "price", Types.INTEGER, 10);
        }
        before.add(row);
        SQLUndoLog log = new SQLUndoLog();
        log.setTableName("sku");
        log.setSqlType(SQLType.UPDATE);
        log.setBeforeImage(before);
        ConnectionProxy connection = Mockito.mock(ConnectionProxy.class);
        SQLUndoDirtyException error = Assertions.assertThrows(
                SQLUndoDirtyException.class, () -> new MySQLUndoUpdateExecutor(log).executeOn(connection));
        Mockito.verifyNoInteractions(connection);
        Assertions.assertTrue(error.getMessage().contains("Ambiguous"));
        Assertions.assertEquals(keyName, row.getFields().get(0).getName());
        Assertions.assertEquals(valueName, row.getFields().get(1).getName());
    }

    @ParameterizedTest
    @ValueSource(strings = {"`priceX", "`price``", "`Price`", "`pricE`"})
    void aPartialQuoteOrCaseMatchCannotAuthorizeRemapping(String original) {
        TableMeta meta = new TableMeta();
        meta.setTableName("sku");
        ColumnMeta price = new ColumnMeta();
        price.setColumnName("price");
        meta.getAllColumns().put("price", price);
        TableRecords before = new TableRecords(meta);
        Row old = new Row();
        addField(old, original, Types.INTEGER, 42);
        before.add(old);
        TableRecords after = new TableRecords(meta);
        Row current = new Row();
        addField(current, "price", Types.INTEGER, 43);
        after.add(current);
        SQLUndoLog log = new SQLUndoLog();
        log.setSqlType(SQLType.UPDATE);
        log.setBeforeImage(before);
        log.setAfterImage(after);
        ConnectionProxy connection = Mockito.mock(ConnectionProxy.class);
        SQLException error = Assertions.assertThrows(
                SQLException.class, () -> new MySQLUndoUpdateExecutor(log).executeOn(connection));
        Assertions.assertTrue(error.getMessage().contains("Ambiguous"));
        Assertions.assertEquals(original, old.getFields().get(0).getName());
        Mockito.verifyNoInteractions(connection);
    }

    @Test
    public void buildUndoSQL() {
        String sql = executor.buildUndoSQL().toLowerCase();
        Assertions.assertNotNull(sql);
        Assertions.assertTrue(sql.contains("update"));
        Assertions.assertTrue(sql.contains("id"));
        Assertions.assertTrue(sql.contains("age"));
    }

    @Test
    public void getUndoRows() {
        Assertions.assertEquals(executor.getUndoRows(), executor.getSqlUndoLog().getBeforeImage());
    }
}
