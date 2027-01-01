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
package org.apache.seata.rm.datasource.sql.struct.cache;

import com.alibaba.druid.pool.DruidDataSource;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.rm.datasource.DataSourceProxy;
import org.apache.seata.rm.datasource.DataSourceProxyTest;
import org.apache.seata.rm.datasource.mock.MockDriver;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Collections;
import java.util.Properties;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The table meta fetch test.
 *
 */
public class MysqlTableMetaCacheTest {

    private static Object[][] columnMetas = new Object[][] {
        new Object[] {"", "", "mt1", "id", Types.INTEGER, "INTEGER", 64, 0, 10, 1, "", "", 0, 0, 64, 1, "NO", "YES"},
        new Object[] {"", "", "mt1", "name1", Types.VARCHAR, "VARCHAR", 64, 0, 10, 0, "", "", 0, 0, 64, 2, "YES", "NO"},
        new Object[] {"", "", "mt1", "name2", Types.VARCHAR, "VARCHAR", 64, 0, 10, 0, "", "", 0, 0, 64, 3, "YES", "NO"},
        new Object[] {"", "", "mt1", "name3", Types.VARCHAR, "VARCHAR", 64, 0, 10, 0, "", "", 0, 0, 64, 4, "YES", "NO"}
    };

    private static Object[][] indexMetas = new Object[][] {
        new Object[] {"PRIMARY", "id", false, "", 3, 0, "A", 34L},
        new Object[] {"name1", "name1", false, "", 3, 1, "A", 34L},
        new Object[] {"name2", "name2", true, "", 3, 2, "A", 34L},
    };

    private static Object[][] tableMetas = new Object[][] {new Object[] {"seata", "", "mt1"}};

    @Test
    public void testTableMeta() {
        TableMetaCache tableMetaCache = getTableMetaCache();
        Assertions.assertNotNull(tableMetaCache);
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            tableMetaCache.getTableMeta(null, null, null);
        });
    }

    private TableMetaCache getTableMetaCache() {
        return TableMetaCacheFactory.getTableMetaCache(JdbcConstants.MYSQL);
    }

    /**
     * The table meta fetch test.
     */
    @Test
    public void getTableMetaTest_0() throws SQLException {

        MockDriver mockDriver = new MockDriver(columnMetas, indexMetas);
        mockDriver.setMockTableMetasReturnValue(tableMetas);
        DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl("jdbc:mock:xxx");
        dataSource.setDriver(mockDriver);

        DataSourceProxy proxy = DataSourceProxyTest.getDataSourceProxy(dataSource);

        TableMeta tableMeta =
                getTableMetaCache().getTableMeta(proxy.getPlainConnection(), "mt1", proxy.getResourceId());

        Assertions.assertEquals("mt1", tableMeta.getTableName());
        Assertions.assertEquals("mt1", tableMeta.getOriginalTableName());
        Assertions.assertEquals("id", tableMeta.getPrimaryKeyOnlyName().get(0));

        Assertions.assertEquals("id", tableMeta.getColumnMeta("id").getColumnName());
        Assertions.assertEquals("id", tableMeta.getAutoIncreaseColumn().getColumnName());
        Assertions.assertEquals(1, tableMeta.getPrimaryKeyMap().size());
        Assertions.assertEquals(Collections.singletonList("id"), tableMeta.getPrimaryKeyOnlyName());

        Assertions.assertEquals(columnMetas.length, tableMeta.getAllColumns().size());

        assertColumnMetaEquals(columnMetas[0], tableMeta.getAllColumns().get("id"));
        assertColumnMetaEquals(columnMetas[1], tableMeta.getAllColumns().get("name1"));
        assertColumnMetaEquals(columnMetas[2], tableMeta.getAllColumns().get("name2"));
        assertColumnMetaEquals(columnMetas[3], tableMeta.getAllColumns().get("name3"));

        Assertions.assertEquals(indexMetas.length, tableMeta.getAllIndexes().size());

        assertIndexMetaEquals(indexMetas[0], tableMeta.getAllIndexes().get("PRIMARY"));
        Assertions.assertEquals(
                IndexType.PRIMARY, tableMeta.getAllIndexes().get("PRIMARY").getIndextype());
        assertIndexMetaEquals(indexMetas[1], tableMeta.getAllIndexes().get("name1"));
        Assertions.assertEquals(
                IndexType.UNIQUE, tableMeta.getAllIndexes().get("name1").getIndextype());

        indexMetas = new Object[][] {};
        mockDriver.setMockIndexMetasReturnValue(indexMetas);
        Assertions.assertThrows(ShouldNeverHappenException.class, () -> {
            getTableMetaCache().getTableMeta(proxy.getPlainConnection(), "mt2", proxy.getResourceId());
        });

        mockDriver.setMockColumnsMetasReturnValue(null);
        Assertions.assertThrows(ShouldNeverHappenException.class, () -> {
            getTableMetaCache().getTableMeta(proxy.getPlainConnection(), "mt2", proxy.getResourceId());
        });
    }

    @Test
    public void refreshTest_0() throws SQLException {
        MockDriver mockDriver = new MockDriver(columnMetas, indexMetas);

        DruidDataSource druidDataSource = new DruidDataSource();
        druidDataSource.setUrl("jdbc:mock:xxx");
        druidDataSource.setDriver(mockDriver);

        DataSourceProxy dataSourceProxy = DataSourceProxyTest.getDataSourceProxy(druidDataSource);

        TableMeta tableMeta = getTableMetaCache()
                .getTableMeta(dataSourceProxy.getPlainConnection(), "t1", dataSourceProxy.getResourceId());
        // change the columns meta
        columnMetas = new Object[][] {
            new Object[] {"", "", "mt1", "id", Types.INTEGER, "INTEGER", 64, 0, 10, 1, "", "", 0, 0, 64, 1, "NO", "YES"
            },
            new Object[] {
                "", "", "mt1", "name1", Types.VARCHAR, "VARCHAR", 65, 0, 10, 0, "", "", 0, 0, 64, 2, "YES", "NO"
            },
            new Object[] {
                "", "", "mt1", "name2", Types.VARCHAR, "VARCHAR", 64, 0, 10, 0, "", "", 0, 0, 64, 3, "YES", "NO"
            },
            new Object[] {
                "", "", "mt1", "name3", Types.VARCHAR, "VARCHAR", 64, 0, 10, 0, "", "", 0, 0, 64, 4, "YES", "NO"
            }
        };
        mockDriver.setMockColumnsMetasReturnValue(columnMetas);
        getTableMetaCache().refresh(dataSourceProxy.getPlainConnection(), dataSourceProxy.getResourceId());
    }

    @Test
    public void testSimilarTableNamesDoNotMixColumnMetadata() throws SQLException {
        Object[][] columns = new Object[][] {
            columnMeta("bill_storage_data_0", "id", 1),
            columnMeta("bill_storage", "id", 1),
            columnMeta("bill_storage", "amount", 2),
            columnMeta("bill_storage_data_0", "description", 99)
        };

        TableMeta tableMeta = resultSetMetaToSchema("bill_storage", true, columns);

        Assertions.assertEquals("bill_storage", tableMeta.getTableName());
        Assertions.assertEquals("seata.`bill_storage`", tableMeta.getOriginalTableName());
        Assertions.assertEquals(2, tableMeta.getAllColumns().size());
        Assertions.assertTrue(tableMeta.getAllColumns().containsKey("id"));
        Assertions.assertTrue(tableMeta.getAllColumns().containsKey("amount"));
        Assertions.assertFalse(tableMeta.getAllColumns().containsKey("description"));
        Assertions.assertEquals(Collections.singletonList("id"), tableMeta.getPrimaryKeyOnlyName());
        Assertions.assertTrue(tableMeta.getColumnMeta("amount").isCaseSensitive());
    }

    @Test
    public void testTableNamesAreCaseInsensitiveWhenIdentifiersAreNotMixedCase() throws SQLException {
        Object[][] columns =
                new Object[][] {columnMeta("bill_storage_data_0", "id", 1), columnMeta("bill_storage", "id", 1)};

        TableMeta tableMeta = resultSetMetaToSchema("BILL_STORAGE", false, columns);

        Assertions.assertEquals(1, tableMeta.getAllColumns().size());
        Assertions.assertEquals(Collections.singletonList("id"), tableMeta.getPrimaryKeyOnlyName());
    }

    @Test
    public void testCaseSensitiveTableNamesAreNotCombined() throws SQLException {
        Object[][] columns = new Object[][] {columnMeta("BILL_STORAGE", "id", 1), columnMeta("bill_storage", "id", 1)};

        TableMeta tableMeta = resultSetMetaToSchema("bill_storage", true, columns);

        Assertions.assertEquals(1, tableMeta.getAllColumns().size());
        Assertions.assertEquals(Collections.singletonList("id"), tableMeta.getPrimaryKeyOnlyName());
    }

    @Test
    public void testCaseInsensitiveDuplicateColumnsRemainUnsupported() {
        Object[][] columns = new Object[][] {columnMeta("bill_storage", "id", 1), columnMeta("bill_storage", "ID", 2)};

        Assertions.assertThrows(
                NotSupportYetException.class, () -> resultSetMetaToSchema("bill_storage", true, columns));
    }

    @ParameterizedTest
    @ValueSource(ints = {Types.DATE, Types.SMALLINT})
    void yearSnapshotsKeepNumericValuesAndNullsWithoutChangingDates(int jdbcType) throws SQLException {
        Object[] year = columnMeta("events", "event_year", 2);
        year[4] = jdbcType;
        year[5] = "YEAR";
        Object[] date = columnMeta("events", "event_date", 3);
        date[4] = Types.DATE;
        date[5] = "DATE";
        TableMeta meta =
                resultSetMetaToSchema("events", true, new Object[][] {columnMeta("events", "id", 1), year, date});

        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(3);
        when(columns.getColumnName(1)).thenReturn("id");
        when(columns.getColumnName(2)).thenReturn("event_year");
        when(columns.getColumnName(3)).thenReturn("event_date");
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getObject(1)).thenReturn(1, 2, 3);
        if (jdbcType == Types.DATE) {
            when(rs.getObject(2)).thenReturn(Date.valueOf("2020-01-01"), Date.valueOf("2000-01-01"), null);
        } else {
            when(rs.getObject(2)).thenReturn((short) 2020, (short) 0, null);
        }
        when(rs.getShort(2)).thenReturn((short) 2020, (short) 0, (short) 0);
        when(rs.wasNull()).thenReturn(false, false, true);
        Date eventDate = Date.valueOf("2020-02-29");
        when(rs.getObject(3)).thenReturn(eventDate);

        TableRecords image = TableRecords.buildRecords(meta, rs);
        Assertions.assertEquals(Types.SMALLINT, meta.getColumnMeta("event_year").getDataType());
        Field firstYear = image.getRows().get(0).getFields().get(1);
        Assertions.assertEquals(Types.SMALLINT, firstYear.getType());
        Assertions.assertEquals((short) 2020, firstYear.getValue());
        Assertions.assertEquals(
                (short) 0, image.getRows().get(1).getFields().get(1).getValue());
        Assertions.assertNull(image.getRows().get(2).getFields().get(1).getValue());
        Field calendarDate = image.getRows().get(0).getFields().get(2);
        Assertions.assertEquals(Types.DATE, calendarDate.getType());
        Assertions.assertEquals(eventDate, calendarDate.getValue());
    }

    private Object[] columnMeta(String tableName, String columnName, int ordinalPosition) {
        Object[] column = columnMetas[0].clone();
        column[2] = tableName;
        column[3] = columnName;
        column[15] = ordinalPosition;
        return column;
    }

    private TableMeta resultSetMetaToSchema(String tableName, boolean mixedCaseIdentifiers, Object[][] columns)
            throws SQLException {
        Object[][] indexes = new Object[][] {new Object[] {"PRIMARY", "id", false, "", 3, 0, "A", 34L}};
        MockDriver mockDriver = new MockDriver(columns, indexes);
        try (Connection connection = mockDriver.connect("jdbc:mock:xxx", new Properties())) {
            DatabaseMetaData databaseMetaData = spy(connection.getMetaData());
            // The mock driver returns every column when no table matches, reproducing broad metadata results.
            ResultSet allColumns = databaseMetaData.getColumns("", "", "", "%");
            doReturn(allColumns).when(databaseMetaData).getColumns("", "", tableName, "%");
            doReturn(mixedCaseIdentifiers).when(databaseMetaData).supportsMixedCaseIdentifiers();

            ResultSetMetaData resultSetMetaData = mock(ResultSetMetaData.class);
            when(resultSetMetaData.getCatalogName(1)).thenReturn("");
            when(resultSetMetaData.getSchemaName(1)).thenReturn("");
            when(resultSetMetaData.getTableName(1)).thenReturn(tableName);
            when(resultSetMetaData.isCaseSensitive(2)).thenReturn(true);
            when(resultSetMetaData.isCaseSensitive(99))
                    .thenThrow(new SQLException("Column ordinal belongs to another table"));

            return new MysqlTableMetaCache()
                    .resultSetMetaToSchema(resultSetMetaData, databaseMetaData, "seata.`" + tableName + "`");
        }
    }

    private void assertColumnMetaEquals(Object[] expected, ColumnMeta actual) {
        Assertions.assertEquals(expected[0], actual.getTableCat());
        Assertions.assertEquals(expected[3], actual.getColumnName());
        Assertions.assertEquals(expected[4], actual.getDataType());
        Assertions.assertEquals(expected[5], actual.getDataTypeName());
        Assertions.assertEquals(expected[6], actual.getColumnSize());
        Assertions.assertEquals(expected[7], actual.getDecimalDigits());
        Assertions.assertEquals(expected[8], actual.getNumPrecRadix());
        Assertions.assertEquals(expected[9], actual.getNullAble());
        Assertions.assertEquals(expected[10], actual.getRemarks());
        Assertions.assertEquals(expected[11], actual.getColumnDef());
        Assertions.assertEquals(expected[12], actual.getSqlDataType());
        Assertions.assertEquals(expected[13], actual.getSqlDatetimeSub());
        Assertions.assertEquals(expected[14], actual.getCharOctetLength());
        Assertions.assertEquals(expected[15], actual.getOrdinalPosition());
        Assertions.assertEquals(expected[16], actual.getIsNullAble());
        Assertions.assertEquals(expected[17], actual.getIsAutoincrement());
    }

    private void assertIndexMetaEquals(Object[] expected, IndexMeta actual) {
        Assertions.assertEquals(expected[0], actual.getIndexName());
        Assertions.assertEquals(expected[3], actual.getIndexQualifier());
        Assertions.assertEquals(expected[4], (int) actual.getType());
        Assertions.assertEquals(expected[5], actual.getOrdinalPosition());
        Assertions.assertEquals(expected[6], actual.getAscOrDesc());
        Assertions.assertEquals(expected[7], actual.getCardinality());
    }
}
