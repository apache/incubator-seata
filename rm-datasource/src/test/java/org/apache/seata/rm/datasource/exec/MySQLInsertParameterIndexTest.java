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

import org.apache.seata.rm.datasource.PreparedStatementProxy;
import org.apache.seata.rm.datasource.exec.mysql.MySQLInsertExecutor;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.sqlparser.SQLInsertRecognizer;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.IndexMeta;
import org.apache.seata.sqlparser.struct.IndexType;
import org.apache.seata.sqlparser.struct.SqlMethodExpr;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class MySQLInsertParameterIndexTest {

    @Test
    void expressionsAndQuotedQuestionMarksDoNotShiftPrimaryKeyParameters() throws SQLException {
        String sql = "INSERT INTO yy (v, yr, id) VALUES (? + 0, ?, '?'), ('?', ?, ?)";
        Map<Integer, ArrayList<Object>> parameters = new HashMap<>();
        parameters.put(1, new ArrayList<>(Collections.singletonList(24)));
        parameters.put(2, new ArrayList<>(Collections.singletonList(25)));
        parameters.put(3, new ArrayList<>(Collections.singletonList("0")));
        parameters.put(4, new ArrayList<>(Collections.singletonList("new")));

        Map<String, List<Object>> keys = keys(sql, parameters);
        assertThat(keys.get("yr")).containsExactly(2025, 2000);
        assertThat(keys.get("id")).containsExactly("?", "new");
    }

    @Test
    void repeatsLiteralKeysForEachBatchEntryInValuesRowOrder() throws SQLException {
        String sql = "INSERT INTO yy (yr, id) VALUES (24, ?), (?, 'constant')";
        Map<Integer, ArrayList<Object>> parameters = new HashMap<>();
        parameters.put(1, new ArrayList<>(Arrays.asList("a", "b")));
        parameters.put(2, new ArrayList<>(Arrays.asList(70, 69)));

        Map<String, List<Object>> keys = keys(sql, parameters);
        assertThat(keys.get("yr")).containsExactly(2024, 2024, 1970, 2069);
        assertThat(keys.get("id")).containsExactly("a", "b", "constant", "constant");
    }

    @Test
    void recognizersWithoutAnIndexStillCountMethodParameters() {
        SQLInsertRecognizer recognizer = mock(SQLInsertRecognizer.class, CALLS_REAL_METHODS);
        List<Object> row = Arrays.asList(new SqlMethodExpr(2), "?");
        when(recognizer.getInsertRows(anyCollection())).thenReturn(Collections.singletonList(row));
        PreparedStatementProxy statement = mock(PreparedStatementProxy.class);
        when(statement.getParameters())
                .thenReturn(Collections.singletonMap(3, new ArrayList<>(Collections.singletonList(42))));
        MySQLInsertExecutor executor = spy(new MySQLInsertExecutor(statement, (s, args) -> null, recognizer));
        doReturn(Collections.singletonMap("id", 1)).when(executor).getPkIndex();
        doReturn(JdbcConstants.MYSQL).when(executor).getDbType();
        assertThat(executor.parsePkValuesFromStatement().get("id")).isEqualTo(Collections.singletonList(42));
    }

    @Test
    void quotedQuestionMarkPrimaryKeyNeedsNoParameter() throws SQLException {
        Map<String, List<Object>> keys = keys("INSERT INTO yy (yr, id) VALUES (24, '?')", Collections.emptyMap());
        assertThat(keys.get("id")).containsExactly("?");
        assertThat(keys.get("yr")).containsExactly(2024);
    }

    private Map<String, List<Object>> keys(String sql, Map<Integer, ArrayList<Object>> parameters) throws SQLException {
        ColumnMeta year = new ColumnMeta();
        year.setColumnName("yr");
        year.setDataTypeName("YEAR");
        ColumnMeta id = new ColumnMeta();
        id.setColumnName("id");
        id.setDataTypeName("VARCHAR");
        IndexMeta pk = new IndexMeta();
        pk.setIndextype(IndexType.PRIMARY);
        pk.setValues(Arrays.asList(year, id));
        TableMeta table = new TableMeta();
        table.setTableName("yy");
        table.getAllIndexes().put("PRIMARY", pk);

        PreparedStatementProxy statement = mock(PreparedStatementProxy.class);
        when(statement.getParameters()).thenReturn(parameters);
        when(statement.getTargetSqlType(anyInt(), anyInt())).thenReturn(null);
        MySQLInsertExecutor executor = spy(new MySQLInsertExecutor(
                statement,
                (s, args) -> null,
                SQLVisitorFactory.get(sql, JdbcConstants.MYSQL).get(0)));
        doReturn(table).when(executor).getTableMeta();
        doReturn(JdbcConstants.MYSQL).when(executor).getDbType();
        executor.beforeImage();
        return executor.getPkValues();
    }
}
