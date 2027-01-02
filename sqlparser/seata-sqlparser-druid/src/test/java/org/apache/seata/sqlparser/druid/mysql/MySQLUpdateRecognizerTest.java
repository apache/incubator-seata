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
package org.apache.seata.sqlparser.druid.mysql;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.expr.MySqlCharExpr;
import com.alibaba.druid.sql.dialect.mysql.ast.expr.MySqlOrderingExpr;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.sqlparser.EscapeHandler;
import org.apache.seata.sqlparser.EscapeHandlerFactory;
import org.apache.seata.sqlparser.EscapeSymbol;
import org.apache.seata.sqlparser.ParametersHolder;
import org.apache.seata.sqlparser.SQLParsingException;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.druid.AbstractRecognizerTest;
import org.apache.seata.sqlparser.druid.mariadb.MariadbUpdateRecognizer;
import org.apache.seata.sqlparser.druid.polardbx.PolarDBXUpdateRecognizer;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * The type My sql update recognizer test.
 */
public class MySQLUpdateRecognizerTest extends AbstractRecognizerTest {

    @Test
    void physicalImageNamesDoNotChangeTheLegacyRecognizerContract() {
        try (MockedStatic<EscapeHandlerFactory> factory = mysqlEscapeHandler()) {
            String sql = "UPDATE shop.sku SET shop.sku.price = 1, `shop`.`sku`.`sku.price` = 2, "
                    + "shop.sku.`a``b` = 3, shop.sku.intersect = 4";
            SQLStatement ast =
                    SQLUtils.parseStatements(sql, JdbcConstants.MYSQL).get(0);
            for (MySQLUpdateRecognizer recognizer : Arrays.asList(
                    new MySQLUpdateRecognizer(sql, ast),
                    new MariadbUpdateRecognizer(sql, ast),
                    new PolarDBXUpdateRecognizer(sql, ast))) {
                assertEquals(
                        "shop.sku.price", recognizer.getUpdateColumnsUnEscape().get(0));
                assertEquals(
                        Arrays.asList("price", "sku.price", "a`b", "intersect"),
                        recognizer.getUpdateColumnNamesForImage());
            }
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
                    joinSql,
                    SQLUtils.parseStatements(joinSql, JdbcConstants.MYSQL).get(0));
            assertEquals(Collections.singletonList("t1.price"), join.getUpdateColumnsUnEscape());
            assertNull(join.getUpdateColumnNamesForImage());
        }
    }

    @Test
    void ambiguousAnsiQuotesRetainTheLegacyPathOrFailBeforeDml() {
        try (MockedStatic<EscapeHandlerFactory> factory = mysqlEscapeHandler()) {
            for (String sql :
                    Arrays.asList("UPDATE sku SET \"a\\b\" = 1", "UPDATE sku s SET s.\"a\\z\" = 1, `sku.price` = 2")) {
                MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, getSQLStatement(sql));
                assertThrows(NotSupportYetException.class, recognizer::getUpdateColumnNamesForImage);
            }
        }
    }

    @Test
    void backslashesOutsideTheIdentifierDoNotChangeTheProjection() {
        String sql = "UPDATE sku SET \"sku.price\" = 1, \"a\"\"b\" = 'a\\b', `c\\d` = 2 /* path\\file */";
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, getSQLStatement(sql));
        assertEquals(Arrays.asList("sku.price", "a\"b", "c\\d"), recognizer.getUpdateColumnNamesForImage());
    }

    @Test
    void aNormalizedRightHandIdentifierCannotShadowTheTarget() {
        String sql = "UPDATE sku SET \"price\" = IF(id = 1, \"pri\\ce\", 2) WHERE id = 1";
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, getSQLStatement(sql));
        assertEquals(Collections.singletonList("price"), recognizer.getUpdateColumnNamesForImage());
    }

    @Test
    void quotedTargetsAreCheckedAtTheirOwnPositionAcrossABatch() {
        String prefix = "UPDATE sku SET \"price\" = 1 WHERE id = 1;";
        String sql = prefix + "UPDATE sku SET amount = \"pri\\ce\" WHERE id = 2";
        List<SQLStatement> statements = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer first = new MySQLUpdateRecognizer(sql, statements.get(0));
        MySQLUpdateRecognizer second = new MySQLUpdateRecognizer(sql, statements.get(1));
        MySQLUpdateRecognizer.prepareBatchIdentifiers(sql, Arrays.asList(first, second));
        assertEquals(Collections.singletonList("price"), first.getUpdateColumnNamesForImage());
        assertEquals(Collections.singletonList("amount"), second.getUpdateColumnNamesForImage());

        String invalid = prefix + "UPDATE sku s SET amount = IF(id = 1, 2, 3), s.\"pri\\ce\" = 0 WHERE id = 2";
        List<SQLStatement> invalidStatements = SQLUtils.parseStatements(invalid, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer target = new MySQLUpdateRecognizer(invalid, invalidStatements.get(1));
        assertThrows(NotSupportYetException.class, target::getUpdateColumnNamesForImage);
    }

    @Test
    void physicalImageNamesHandleUnqualifiedAndAnsiQuotedIdentifiers() {
        try (MockedStatic<EscapeHandlerFactory> factory = mysqlEscapeHandler()) {
            String sql = "UPDATE sku SET price = 1, \"sku.price\" = 2, `a``b` = 3";
            MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, getSQLStatement(sql));
            assertEquals(Arrays.asList("price", "sku.price", "a`b"), recognizer.getUpdateColumnNamesForImage());
        }
    }

    private MockedStatic<EscapeHandlerFactory> mysqlEscapeHandler() {
        // In the standalone parser module, the runtime SPI is not on the classpath.
        // Use the actual core implementation of delColNameEscape with the MySQL quote symbol.
        EscapeHandler handler = mock(EscapeHandler.class, CALLS_REAL_METHODS);
        when(handler.getEscapeSymbol()).thenReturn(new EscapeSymbol('`'));
        MockedStatic<EscapeHandlerFactory> factory = mockStatic(EscapeHandlerFactory.class);
        factory.when(() -> EscapeHandlerFactory.getEscapeHandler(JdbcConstants.MYSQL))
                .thenReturn(handler);
        factory.when(() -> EscapeHandlerFactory.getEscapeHandler(JdbcConstants.MARIADB))
                .thenReturn(handler);
        factory.when(() -> EscapeHandlerFactory.getEscapeHandler(JdbcConstants.POLARDBX))
                .thenReturn(handler);
        return factory;
    }

    /**
     * Update recognizer test 0.
     */
    @Test
    public void updateRecognizerTest_0() {

        String sql = "UPDATE t1 SET name = 'name1' WHERE id = 'id1'";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(1, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals("name", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals("id = 'id1'", mySQLUpdateRecognizer.getWhereCondition());
    }

    /**
     * Update recognizer test 1.
     */
    @Test
    public void updateRecognizerTest_1() {

        String sql = "UPDATE t1 SET name1 = 'name1', name2 = 'name2' WHERE id = 'id1'";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(2, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals(
                "name1", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals(
                "name2", mySQLUpdateRecognizer.getUpdateColumns().get(1));
        Assertions.assertEquals("name2", mySQLUpdateRecognizer.getUpdateValues().get(1));
        Assertions.assertEquals("id = 'id1'", mySQLUpdateRecognizer.getWhereCondition());
    }

    /**
     * Update recognizer test 2.
     */
    @Test
    public void updateRecognizerTest_2() {

        String sql = "UPDATE t1 SET name1 = 'name1', name2 = 'name2' WHERE id = ?";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(2, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals(
                "name1", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals(
                "name2", mySQLUpdateRecognizer.getUpdateColumns().get(1));
        Assertions.assertEquals("name2", mySQLUpdateRecognizer.getUpdateValues().get(1));

        ArrayList<List<Object>> paramAppenderList = new ArrayList<>();
        String whereCondition = mySQLUpdateRecognizer.getWhereCondition(
                new ParametersHolder() {
                    @Override
                    public Map<Integer, ArrayList<Object>> getParameters() {
                        ArrayList<Object> idParam = new ArrayList<>();
                        idParam.add("id1");
                        Map result = new HashMap();
                        result.put(1, idParam);
                        return result;
                    }
                },
                paramAppenderList);

        Assertions.assertEquals(Collections.singletonList(Collections.singletonList("id1")), paramAppenderList);

        Assertions.assertEquals("id = ?", whereCondition);
    }

    /**
     * Update recognizer test 3.
     */
    @Test
    public void updateRecognizerTest_3() {

        String sql = "UPDATE t1 SET name1 = 'name1', name2 = 'name2' WHERE id in (?, ?)";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(2, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals(
                "name1", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals(
                "name2", mySQLUpdateRecognizer.getUpdateColumns().get(1));
        Assertions.assertEquals("name2", mySQLUpdateRecognizer.getUpdateValues().get(1));

        ArrayList<List<Object>> paramAppenderList = new ArrayList<>();
        String whereCondition = mySQLUpdateRecognizer.getWhereCondition(
                new ParametersHolder() {
                    @Override
                    public Map<Integer, ArrayList<Object>> getParameters() {
                        ArrayList<Object> id1Param = new ArrayList<>();
                        id1Param.add("id1");
                        ArrayList<Object> id2Param = new ArrayList<>();
                        id2Param.add("id2");
                        Map result = new HashMap();
                        result.put(1, id1Param);
                        result.put(2, id2Param);
                        return result;
                    }
                },
                paramAppenderList);

        Assertions.assertEquals(Collections.singletonList(Arrays.asList("id1", "id2")), paramAppenderList);

        Assertions.assertEquals("id IN (?, ?)", whereCondition);
    }

    /**
     * Update recognizer test 4.
     */
    @Test
    public void updateRecognizerTest_4() {

        String sql = "UPDATE t1 SET name1 = 'name1', name2 = 'name2' WHERE id in (?, ?) and name1 = ?";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(2, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals(
                "name1", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals(
                "name2", mySQLUpdateRecognizer.getUpdateColumns().get(1));
        Assertions.assertEquals("name2", mySQLUpdateRecognizer.getUpdateValues().get(1));

        ArrayList<List<Object>> paramAppenderList = new ArrayList<>();
        String whereCondition = mySQLUpdateRecognizer.getWhereCondition(
                new ParametersHolder() {
                    @Override
                    public Map<Integer, ArrayList<Object>> getParameters() {
                        ArrayList<Object> id1Param = new ArrayList<>();
                        id1Param.add("id1");
                        ArrayList<Object> id2Param = new ArrayList<>();
                        id2Param.add("id2");
                        ArrayList<Object> name1Param = new ArrayList<>();
                        name1Param.add("name");
                        Map result = new HashMap();
                        result.put(1, id1Param);
                        result.put(2, id2Param);
                        result.put(3, name1Param);
                        return result;
                    }
                },
                paramAppenderList);

        Assertions.assertEquals(Collections.singletonList(Arrays.asList("id1", "id2", "name")), paramAppenderList);

        Assertions.assertEquals("id IN (?, ?)\nAND name1 = ?", whereCondition);
    }

    /**
     * Update recognizer test 5.
     */
    @Test
    public void updateRecognizerTest_5() {

        String sql = "UPDATE t1 SET name1 = 'name1', name2 = 'name2' WHERE id between ? and ?";

        SQLStatement statement = getSQLStatement(sql);

        MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(sql, statement);

        Assertions.assertEquals(sql, mySQLUpdateRecognizer.getOriginalSQL());
        Assertions.assertEquals("t1", mySQLUpdateRecognizer.getTableName());
        Assertions.assertEquals(2, mySQLUpdateRecognizer.getUpdateColumns().size());
        Assertions.assertEquals(
                "name1", mySQLUpdateRecognizer.getUpdateColumns().get(0));
        Assertions.assertEquals("name1", mySQLUpdateRecognizer.getUpdateValues().get(0));
        Assertions.assertEquals(
                "name2", mySQLUpdateRecognizer.getUpdateColumns().get(1));
        Assertions.assertEquals("name2", mySQLUpdateRecognizer.getUpdateValues().get(1));

        ArrayList<List<Object>> paramAppenderList = new ArrayList<>();
        String whereCondition = mySQLUpdateRecognizer.getWhereCondition(
                new ParametersHolder() {
                    @Override
                    public Map<Integer, ArrayList<Object>> getParameters() {
                        ArrayList<Object> id1Param = new ArrayList<>();
                        id1Param.add("id1");
                        ArrayList<Object> id2Param = new ArrayList<>();
                        id2Param.add("id2");
                        Map result = new HashMap();
                        result.put(1, id1Param);
                        result.put(2, id2Param);
                        return result;
                    }
                },
                paramAppenderList);

        Assertions.assertEquals(Collections.singletonList(Arrays.asList("id1", "id2")), paramAppenderList);
        Assertions.assertEquals("id BETWEEN ? AND ?", whereCondition);
    }

    @Test
    public void testGetSqlType() {
        String sql = "update t set n = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);

        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        Assertions.assertEquals(recognizer.getSQLType(), SQLType.UPDATE);
    }

    @Test
    public void testGetUpdateColumns() {
        // test with normal
        String sql = "update t set a = ?, b = ?, c = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        List<String> updateColumns = recognizer.getUpdateColumns();
        Assertions.assertEquals(updateColumns.size(), 3);

        // test with alias
        sql = "update t set a.a = ?, a.b = ?, a.c = ?";
        asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        updateColumns = recognizer.getUpdateColumns();
        Assertions.assertEquals(updateColumns.size(), 3);

        // test with error
        Assertions.assertThrows(SQLParsingException.class, () -> {
            String s = "update t set a = a";
            List<SQLStatement> sqlStatements = SQLUtils.parseStatements(s, JdbcConstants.MYSQL);
            SQLUpdateStatement sqlUpdateStatement = (SQLUpdateStatement) sqlStatements.get(0);
            List<SQLUpdateSetItem> updateSetItems = sqlUpdateStatement.getItems();
            for (SQLUpdateSetItem updateSetItem : updateSetItems) {
                updateSetItem.setColumn(new MySqlCharExpr());
            }
            MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(s, sqlUpdateStatement);
            mySQLUpdateRecognizer.getUpdateColumns();
        });
    }

    @Test
    public void testGetUpdateDatabaseNameColumns() {
        // test with normal
        String sql = "update d.t set d.t.a = ?, d.t.b = ?, d.t.c = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        List<String> updateColumns = recognizer.getUpdateColumns();
        Assertions.assertEquals(updateColumns.size(), 3);

        // test with alias
        sql = "update t set a.a = ?, a.b = ?, a.c = ?";
        asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        updateColumns = recognizer.getUpdateColumns();
        Assertions.assertEquals(updateColumns.size(), 3);

        // test with error
        Assertions.assertThrows(SQLParsingException.class, () -> {
            String s = "update t set a = a";
            List<SQLStatement> sqlStatements = SQLUtils.parseStatements(s, JdbcConstants.MYSQL);
            SQLUpdateStatement sqlUpdateStatement = (SQLUpdateStatement) sqlStatements.get(0);
            List<SQLUpdateSetItem> updateSetItems = sqlUpdateStatement.getItems();
            for (SQLUpdateSetItem updateSetItem : updateSetItems) {
                updateSetItem.setColumn(new MySqlCharExpr());
            }
            MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(s, sqlUpdateStatement);
            mySQLUpdateRecognizer.getUpdateColumns();
        });
    }

    @Test
    public void testGetUpdateValues() {
        // test with normal
        String sql = "update t set a = ?, b = ?, c = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        List<Object> updateValues = recognizer.getUpdateValues();
        Assertions.assertEquals(updateValues.size(), 3);

        // test with values
        sql = "update t set a = 1, b = 2, c = 3";
        asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        updateValues = recognizer.getUpdateValues();
        Assertions.assertEquals(updateValues.size(), 3);

        // test with error
        Assertions.assertThrows(SQLParsingException.class, () -> {
            String s = "update t set a = ?";
            List<SQLStatement> sqlStatements = SQLUtils.parseStatements(s, JdbcConstants.MYSQL);
            SQLUpdateStatement sqlUpdateStatement = (SQLUpdateStatement) sqlStatements.get(0);
            List<SQLUpdateSetItem> updateSetItems = sqlUpdateStatement.getItems();
            for (SQLUpdateSetItem updateSetItem : updateSetItems) {
                updateSetItem.setValue(new MySqlOrderingExpr());
            }
            MySQLUpdateRecognizer mySQLUpdateRecognizer = new MySQLUpdateRecognizer(s, sqlUpdateStatement);
            mySQLUpdateRecognizer.getUpdateValues();
        });
    }

    @Test
    public void testGetTableAlias() {
        String sql = "update t set a = ?, b = ?, c = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);

        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        Assertions.assertNull(recognizer.getTableAlias());
    }

    @Test
    public void testUpdateJoinSql() {
        String sql = "update t1 inner join t2 on t1.id = t2.id set name = ?, age = ?";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        String tableName = recognizer.getTableName();
        Assertions.assertEquals("t1 INNER JOIN t2 ON t1.id = t2.id#t1#t2", tableName);
    }

    @Override
    public String getDbType() {
        return JdbcConstants.MYSQL;
    }

    @Test
    public void testGetUpdateColumns_2() {
        String sql = "update t set `a` = 1, `b` = 2, `c` = 3";
        List<SQLStatement> asts = SQLUtils.parseStatements(sql, JdbcConstants.MYSQL);
        MySQLUpdateRecognizer recognizer = new MySQLUpdateRecognizer(sql, asts.get(0));
        List<String> updateColumns = recognizer.getUpdateColumns();
        for (String updateColumn : updateColumns) {
            Assertions.assertTrue(updateColumn.contains("`"));
        }
    }
}
