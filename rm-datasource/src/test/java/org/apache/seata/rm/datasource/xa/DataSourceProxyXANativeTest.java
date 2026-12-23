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
package org.apache.seata.rm.datasource.xa;

import com.oceanbase.jdbc.OceanBaseConnection;
import com.oceanbase.jdbc.OceanBaseXaConnection;
import com.oceanbase.jdbc.jdbc2.optional.JDBC4MysqlXAConnection;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.sql.DataSource;
import javax.sql.XAConnection;
import javax.sql.XADataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Tests for DataSourceProxyXANative
 *
 */
public class DataSourceProxyXANativeTest {

    @Test
    public void testGetConnection() throws SQLException {
        // Mock
        Connection connection = Mockito.mock(Connection.class);
        Mockito.when(connection.getAutoCommit()).thenReturn(true);
        DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        Mockito.when(metaData.getURL()).thenReturn("jdbc:mysql:xxx");
        Mockito.when(connection.getMetaData()).thenReturn(metaData);
        XAConnection xaConnection = Mockito.mock(XAConnection.class);
        Mockito.when(xaConnection.getConnection()).thenReturn(connection);
        XADataSource xaDataSource = Mockito.mock(XADataSource.class);
        Mockito.when(xaDataSource.getXAConnection()).thenReturn(xaConnection);
        Mockito.when(xaDataSource.getXAConnection("username", "password")).thenReturn(xaConnection);

        DataSourceProxyXANative dataSourceProxyXANative = new DataSourceProxyXANative(xaDataSource);
        Connection connFromDataSourceProxyXANative = dataSourceProxyXANative.getConnection();

        Assertions.assertTrue(connFromDataSourceProxyXANative instanceof ConnectionProxyXA);
        XAConnection xaConnectionFromProxy =
                ((ConnectionProxyXA) connFromDataSourceProxyXANative).getWrappedXAConnection();
        Assertions.assertSame(xaConnection, xaConnectionFromProxy);
        Connection connectionFromProxy = ((ConnectionProxyXA) connFromDataSourceProxyXANative).getWrappedConnection();
        Assertions.assertSame(connection, connectionFromProxy);

        Connection credentialConnection = dataSourceProxyXANative.getConnection("username", "password");
        Assertions.assertSame(xaConnection, ((ConnectionProxyXA) credentialConnection).getWrappedXAConnection());
    }

    @Test
    public void testOceanBaseUsesCompatibleXAConnectionAndTenantResourceId() throws SQLException {
        String jdbcUrl = "jdbc:oceanbase://localhost:2881/test?useSSL=false";
        String userName = "app_user@app_tenant#cluster";
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        Mockito.when(metaData.getURL()).thenReturn(jdbcUrl);
        Mockito.when(metaData.getUserName()).thenReturn(userName);

        OceanBaseConnection connection = mock(OceanBaseConnection.class);
        Mockito.when(connection.getMetaData()).thenReturn(metaData);
        Mockito.when(connection.getAutoCommit()).thenReturn(true);
        Mockito.when(connection.unwrap(Connection.class)).thenReturn(connection);
        PreparedStatement compatibilityStatement = mock(PreparedStatement.class);
        ResultSet compatibilityResult = mock(ResultSet.class);
        Mockito.when(connection.prepareStatement("SHOW VARIABLES LIKE 'ob_compatibility_mode'"))
                .thenReturn(compatibilityStatement);
        Mockito.when(compatibilityStatement.executeQuery()).thenReturn(compatibilityResult);
        Mockito.when(compatibilityResult.next()).thenReturn(true);
        Mockito.when(compatibilityResult.getString(2)).thenReturn("MYSQL");

        XAConnection initializationXAConnection = mock(XAConnection.class);
        Mockito.when(initializationXAConnection.getConnection()).thenReturn(connection);
        XADataSource xaDataSource = mock(XADataSource.class, withSettings().extraInterfaces(DataSource.class));
        Mockito.when(xaDataSource.getXAConnection()).thenReturn(initializationXAConnection);
        Mockito.when(((DataSource) xaDataSource).getConnection()).thenReturn(connection);
        Mockito.when(((DataSource) xaDataSource).getConnection("app_user", "password"))
                .thenReturn(connection);

        DataSourceProxyXANative proxy = new DataSourceProxyXANative(xaDataSource);
        ConnectionProxyXA result = (ConnectionProxyXA) proxy.getConnection();

        Assertions.assertEquals("jdbc:oceanbase://localhost:2881/test/app_tenant#cluster", proxy.getResourceId());
        Assertions.assertInstanceOf(JDBC4MysqlXAConnection.class, result.getWrappedXAConnection());
        Assertions.assertSame(connection, result.getWrappedConnection());
        Mockito.verify(xaDataSource).getXAConnection();
        Mockito.verify((DataSource) xaDataSource).getConnection();

        proxy.setDbType(JdbcConstants.OCEANBASE_ORACLE);
        ConnectionProxyXA oracleResult = (ConnectionProxyXA) proxy.getConnection("app_user", "password");
        Assertions.assertInstanceOf(OceanBaseXaConnection.class, oracleResult.getWrappedXAConnection());
        Assertions.assertSame(connection, oracleResult.getWrappedConnection());
        Mockito.verify((DataSource) xaDataSource).getConnection("app_user", "password");
    }

    @Test
    public void testOceanBaseConnectionFailureClosesPhysicalConnection() throws SQLException {
        String jdbcUrl = "jdbc:oceanbase://localhost:2881/test";
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        Mockito.when(metaData.getURL()).thenReturn(jdbcUrl);
        Mockito.when(metaData.getUserName()).thenReturn("app_user@app_tenant#cluster");
        OceanBaseConnection initializationConnection = mock(OceanBaseConnection.class);
        Mockito.when(initializationConnection.getMetaData()).thenReturn(metaData);
        XAConnection initializationXAConnection = mock(XAConnection.class);
        Mockito.when(initializationXAConnection.getConnection()).thenReturn(initializationConnection);

        Connection failingConnection = mock(Connection.class);
        SQLException failure = new SQLException("unwrap failed");
        Mockito.when(failingConnection.unwrap(Connection.class)).thenThrow(failure);
        XADataSource xaDataSource = mock(XADataSource.class, withSettings().extraInterfaces(DataSource.class));
        Mockito.when(xaDataSource.getXAConnection()).thenReturn(initializationXAConnection);
        Mockito.when(((DataSource) xaDataSource).getConnection()).thenReturn(failingConnection);

        DataSourceProxyXANative proxy = new DataSourceProxyXANative(xaDataSource);

        Assertions.assertSame(failure, Assertions.assertThrows(SQLException.class, proxy::getConnection));
        Mockito.verify(failingConnection).close();
    }

    @Test
    public void testOceanBaseXAOnlyDataSourceSupportsBothConnectionMethods() throws SQLException {
        String jdbcUrl = "jdbc:oceanbase://localhost:2881/test";
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        Mockito.when(metaData.getURL()).thenReturn(jdbcUrl);
        Mockito.when(metaData.getUserName()).thenReturn("app_user@app_tenant#cluster");

        Connection initializationConnection = mock(Connection.class);
        Mockito.when(initializationConnection.getMetaData()).thenReturn(metaData);
        XAConnection initializationXAConnection = mock(XAConnection.class);
        Mockito.when(initializationXAConnection.getConnection()).thenReturn(initializationConnection);

        Connection defaultConnection = mock(Connection.class);
        Mockito.when(defaultConnection.getAutoCommit()).thenReturn(true);
        XAConnection defaultXAConnection = mock(XAConnection.class);
        Mockito.when(defaultXAConnection.getConnection()).thenReturn(defaultConnection);

        Connection credentialConnection = mock(Connection.class);
        Mockito.when(credentialConnection.getAutoCommit()).thenReturn(true);
        XAConnection credentialXAConnection = mock(XAConnection.class);
        Mockito.when(credentialXAConnection.getConnection()).thenReturn(credentialConnection);

        XADataSource xaDataSource = mock(XADataSource.class);
        Mockito.when(xaDataSource.getXAConnection()).thenReturn(initializationXAConnection, defaultXAConnection);
        Mockito.when(xaDataSource.getXAConnection("app_user", "password")).thenReturn(credentialXAConnection);

        DataSourceProxyXANative proxy = new DataSourceProxyXANative(xaDataSource);

        ConnectionProxyXA defaultResult = (ConnectionProxyXA) proxy.getConnection();
        ConnectionProxyXA credentialResult = (ConnectionProxyXA) proxy.getConnection("app_user", "password");
        Assertions.assertSame(defaultXAConnection, defaultResult.getWrappedXAConnection());
        Assertions.assertSame(defaultConnection, defaultResult.getWrappedConnection());
        Assertions.assertSame(credentialXAConnection, credentialResult.getWrappedXAConnection());
        Assertions.assertSame(credentialConnection, credentialResult.getWrappedConnection());
    }

    @Test
    public void testOceanBaseConnectionInitializationFailureClosesBorrowedConnection() throws SQLException {
        String jdbcUrl = "jdbc:oceanbase://localhost:2881/test";
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        Mockito.when(metaData.getURL()).thenReturn(jdbcUrl);
        Mockito.when(metaData.getUserName()).thenReturn("app_user@app_tenant#cluster");
        OceanBaseConnection initializationConnection = mock(OceanBaseConnection.class);
        Mockito.when(initializationConnection.getMetaData()).thenReturn(metaData);
        XAConnection initializationXAConnection = mock(XAConnection.class);
        Mockito.when(initializationXAConnection.getConnection()).thenReturn(initializationConnection);

        SQLException failure = new SQLException("getAutoCommit failed");
        SQLException closeFailure = new SQLException("close failed");
        OceanBaseConnection failingConnection = mock(OceanBaseConnection.class);
        Mockito.when(failingConnection.unwrap(Connection.class)).thenReturn(failingConnection);
        Mockito.when(failingConnection.getAutoCommit()).thenThrow(failure);
        Mockito.doThrow(closeFailure).when(failingConnection).close();
        PreparedStatement compatibilityStatement = mock(PreparedStatement.class);
        ResultSet compatibilityResult = mock(ResultSet.class);
        Mockito.when(failingConnection.prepareStatement("SHOW VARIABLES LIKE 'ob_compatibility_mode'"))
                .thenReturn(compatibilityStatement);
        Mockito.when(compatibilityStatement.executeQuery()).thenReturn(compatibilityResult);
        Mockito.when(compatibilityResult.next()).thenReturn(true);
        Mockito.when(compatibilityResult.getString(2)).thenReturn("MYSQL");

        XADataSource xaDataSource = mock(XADataSource.class, withSettings().extraInterfaces(DataSource.class));
        Mockito.when(xaDataSource.getXAConnection()).thenReturn(initializationXAConnection);
        Mockito.when(((DataSource) xaDataSource).getConnection()).thenReturn(failingConnection);
        DataSourceProxyXANative proxy = new DataSourceProxyXANative(xaDataSource);

        RuntimeException actual = Assertions.assertThrows(RuntimeException.class, proxy::getConnection);
        Assertions.assertSame(failure, actual.getCause());
        Assertions.assertArrayEquals(new Throwable[] {closeFailure}, actual.getSuppressed());
        Mockito.verify(failingConnection).close();
    }
}
