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

import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.PreparedStatementProxy;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.SQLVisitorFactory;
import org.apache.seata.sqlparser.SQLUpdateRecognizer;
import org.apache.seata.sqlparser.WhereRecognizer;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySQLWhereParameterTest {

    private final ConnectionProxy connection = mock(ConnectionProxy.class);
    private final PreparedStatement target = mock(PreparedStatement.class);
    private final PreparedStatement lookup = mock(PreparedStatement.class);

    @Test
    void updatePreservesExplicitTypeInsideExpressionAfterSetParameters() throws SQLException {
        String sql = "UPDATE yy SET v = ? WHERE yr = CAST(? AS YEAR) AND tag = ? AND amount = ?";
        PreparedStatementProxy ps = new PreparedStatementProxy(connection, target, sql);
        ps.setObject(1, "0", Types.VARCHAR);
        ps.setObject(2, "0", Types.INTEGER);
        ps.setString(3, "0");
        ps.setObject(4, "12.35", Types.DECIMAL, 2);
        queryImage(ps, sql, "mysql");
        verify(lookup).setObject(1, "0", Types.INTEGER);
        verify(lookup).setObject(2, "0");
        verify(lookup).setObject(3, "12.35", Types.DECIMAL, 2);
        assertThat(ps.getParameters().get(2)).containsExactly("0");
    }

    @Test
    void deleteRetainsExplicitTypesAcrossBatchEntries() throws SQLException {
        String sql = "DELETE FROM yy WHERE yr = ?";
        PreparedStatementProxy ps = new PreparedStatementProxy(connection, target, sql);
        ps.setObject(1, "0", Types.INTEGER);
        ps.addBatch();
        ps.setObject(1, "0", Types.VARCHAR);
        ps.addBatch();
        ps.setObject(1, "0", Types.DECIMAL, 0);
        ps.addBatch();
        when(target.executeBatch()).thenAnswer(invocation -> {
            queryImage(ps, sql, "mysql");
            return new int[] {1, 1, 1};
        });
        ps.executeBatch();
        verify(lookup).setObject(1, "0", Types.INTEGER);
        verify(lookup).setObject(2, "0", Types.VARCHAR);
        verify(lookup).setObject(3, "0", Types.DECIMAL, 0);
    }

    @Test
    void leavesOrdinaryStatementsAndOtherDriversUnchanged() throws SQLException {
        String sql = "DELETE FROM yy WHERE yr = ?";
        PreparedStatementProxy ps = new PreparedStatementProxy(connection, target, sql);
        ps.setString(1, "0");
        queryImage(ps, sql, "mysql");
        verify(lookup).setObject(1, "0");
        ps.setObject(1, "1", Types.INTEGER);
        queryImage(ps, sql, "mariadb");
        verify(lookup).setObject(1, "1");
        queryImage(new StatementProxy<>(connection, target), "DELETE FROM yy WHERE yr = 2025", "mysql");
    }

    private void queryImage(StatementProxy<? extends Statement> ps, String sql, String dbType) throws SQLException {
        when(connection.getDbType()).thenReturn(dbType);
        Connection db = mock(Connection.class);
        when(target.getConnection()).thenReturn(db);
        when(db.prepareStatement(anyString())).thenReturn(lookup);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(columns);
        when(lookup.executeQuery()).thenReturn(rows);
        WhereRecognizer recognizer =
                (WhereRecognizer) SQLVisitorFactory.get(sql, "mysql").get(0);
        BaseTransactionalExecutor<?, ?> executor = recognizer instanceof SQLUpdateRecognizer
                ? new UpdateExecutor<>(ps, null, recognizer)
                : new DeleteExecutor<>(ps, null, recognizer);
        ArrayList<List<Object>> params = new ArrayList<>();
        String where = executor.buildWhereCondition(recognizer, params);
        executor.buildTableRecords(mock(TableMeta.class), "SELECT * FROM yy WHERE " + where, params);
    }
}
