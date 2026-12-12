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

import com.alibaba.druid.pool.DruidDataSource;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.model.ResourceManager;
import org.apache.seata.rm.DefaultResourceManager;
import org.apache.seata.rm.datasource.mock.MockDataSource;
import org.apache.seata.rm.datasource.mock.MockDriver;
import org.apache.seata.rm.datasource.sql.struct.TableMetaCacheFactory;
import org.apache.seata.rm.datasource.undo.UndoLogManagerFactory;
import org.apache.seata.rm.datasource.undo.mysql.MySQLUndoLogManager;
import org.apache.seata.rm.datasource.util.JdbcUtils;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

public class DataSourceProxyTest {

    @Test
    public void test_constructor() {
        DataSource dataSource = new MockDataSource();
        DataSourceProxy dataSourceProxy = new DataSourceProxy(dataSource);
        Assertions.assertEquals(dataSourceProxy.getTargetDataSource(), dataSource);

        DataSourceProxy dataSourceProxy2 = new DataSourceProxy(dataSourceProxy);
        Assertions.assertEquals(dataSourceProxy2.getTargetDataSource(), dataSource);
    }

    @Test
    public void testNotSupportDb() {
        final MockDriver mockDriver = new MockDriver();
        final String username = "username";
        final String jdbcUrl = "jdbc:mock:xxx";

        // create data source
        final DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl(jdbcUrl);
        dataSource.setDriver(mockDriver);
        dataSource.setUsername(username);
        dataSource.setPassword("password");

        Throwable throwable =
                Assertions.assertThrows(IllegalStateException.class, () -> new DataSourceProxy(dataSource));
        assertThat(throwable).hasMessageContaining("AT mode don't support the dbtype");
    }

    @Test
    public void testUndologTableNotExist() {
        DataSource dataSource = new MockDataSource();

        MockedStatic<UndoLogManagerFactory> undoLogManagerFactoryMockedStatic =
                Mockito.mockStatic(UndoLogManagerFactory.class);

        MySQLUndoLogManager mysqlUndoLogManager = mock(MySQLUndoLogManager.class);
        undoLogManagerFactoryMockedStatic
                .when(() -> UndoLogManagerFactory.getUndoLogManager(anyString()))
                .thenReturn(mysqlUndoLogManager);

        doReturn(false).when(mysqlUndoLogManager).hasUndoLogTable(any(Connection.class));

        Throwable throwable =
                Assertions.assertThrows(IllegalStateException.class, () -> new DataSourceProxy(dataSource));
        undoLogManagerFactoryMockedStatic.close();

        assertThat(throwable).hasMessageContaining("table not exist");
    }

    @Test
    public void testOceanBaseCompatibilityModeRouting() throws SQLException {
        DataSourceProxy mysqlProxy = createOceanBaseDataSourceProxy("MYSQL");
        Assertions.assertEquals(org.apache.seata.sqlparser.util.JdbcConstants.MYSQL, mysqlProxy.getDbType());
        Assertions.assertEquals("jdbc:oceanbase://example.invalid:2881/test/test_tenant", mysqlProxy.getResourceId());

        DataSourceProxy oracleProxy = createOceanBaseDataSourceProxy("ORACLE");
        Assertions.assertEquals(org.apache.seata.sqlparser.util.JdbcConstants.OCEANBASE, oracleProxy.getDbType());
        Assertions.assertEquals("jdbc:oceanbase://example.invalid:2881/test/test_tenant", oracleProxy.getResourceId());
    }

    @Test
    public void testExplicitOceanBaseOracleUrlUsesOceanBaseAtDialect() throws SQLException {
        String jdbcUrl = "jdbc:oceanbase:oracle://example.invalid:2881/app";
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(jdbcUrl);
        when(metaData.getUserName()).thenReturn("test@oracle_tenant");

        MySQLUndoLogManager undoLogManager = mock(MySQLUndoLogManager.class);
        when(undoLogManager.hasUndoLogTable(connection)).thenReturn(true);
        DefaultResourceManager resourceManager = mock(DefaultResourceManager.class);
        try (MockedStatic<UndoLogManagerFactory> undoFactory = Mockito.mockStatic(UndoLogManagerFactory.class);
                MockedStatic<DefaultResourceManager> resourceManagerFactory =
                        Mockito.mockStatic(DefaultResourceManager.class);
                MockedStatic<TableMetaCacheFactory> tableMetaFactory =
                        Mockito.mockStatic(TableMetaCacheFactory.class)) {
            undoFactory
                    .when(() -> UndoLogManagerFactory.getUndoLogManager(JdbcConstants.OCEANBASE))
                    .thenReturn(undoLogManager);
            resourceManagerFactory.when(DefaultResourceManager::get).thenReturn(resourceManager);

            DataSourceProxy proxy = new DataSourceProxy(dataSource);

            Assertions.assertEquals(JdbcConstants.OCEANBASE, proxy.getDbType());
            Assertions.assertEquals(
                    "jdbc:oceanbase:oracle://example.invalid:2881/app/oracle_tenant", proxy.getResourceId());
            undoFactory.verify(() -> UndoLogManagerFactory.getUndoLogManager(JdbcConstants.OCEANBASE));
        }
    }

    @Test
    public void testUnsupportedOceanBaseCompatibilityModeFailsFast() {
        IllegalStateException exception = Assertions.assertThrows(
                IllegalStateException.class, () -> createOceanBaseDataSourceProxy("POSTGRESQL"));

        assertThat(exception).hasRootCauseMessage("Unsupported OceanBase compatibility mode: POSTGRESQL");
    }

    @Test
    public void testMissingOceanBaseCompatibilityModeFailsFast() {
        IllegalStateException exception =
                Assertions.assertThrows(IllegalStateException.class, () -> createOceanBaseDataSourceProxy(null, false));

        assertThat(exception).hasRootCauseMessage("OceanBase compatibility mode is unavailable");
    }

    @Test
    public void testOracleLikeDbTypesCaptureUserName() throws SQLException {
        Assertions.assertEquals(
                "test_user",
                createDataSourceProxyForDbType(JdbcConstants.ORACLE).getUserName());
        Assertions.assertEquals(
                "test_user",
                createDataSourceProxyForDbType(JdbcConstants.OCEANBASE_ORACLE).getUserName());
    }

    private DataSourceProxy createOceanBaseDataSourceProxy(String compatibilityMode) throws SQLException {
        return createOceanBaseDataSourceProxy(compatibilityMode, true);
    }

    private DataSourceProxy createOceanBaseDataSourceProxy(String compatibilityMode, boolean hasCompatibilityMode)
            throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        PreparedStatement modeStatement = mock(PreparedStatement.class);
        PreparedStatement variablesStatement = mock(PreparedStatement.class);
        ResultSet modeResult = mock(ResultSet.class);
        ResultSet variablesResult = mock(ResultSet.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn("jdbc:oceanbase://example.invalid:2881/test?useSSL=false");
        when(metaData.getUserName()).thenReturn("test_user@test_tenant");
        when(connection.prepareStatement("SHOW VARIABLES LIKE 'ob_compatibility_mode'"))
                .thenReturn(modeStatement);
        when(modeStatement.executeQuery()).thenReturn(modeResult);
        when(modeResult.next()).thenReturn(hasCompatibilityMode);
        if (hasCompatibilityMode) {
            when(modeResult.getString(2)).thenReturn(compatibilityMode);
        }
        when(connection.prepareStatement("SHOW VARIABLES")).thenReturn(variablesStatement);
        when(variablesStatement.executeQuery()).thenReturn(variablesResult);
        when(variablesResult.next()).thenReturn(false);

        MySQLUndoLogManager undoLogManager = mock(MySQLUndoLogManager.class);
        when(undoLogManager.hasUndoLogTable(connection)).thenReturn(true);
        DefaultResourceManager resourceManager = mock(DefaultResourceManager.class);
        try (MockedStatic<UndoLogManagerFactory> undoFactory = Mockito.mockStatic(UndoLogManagerFactory.class);
                MockedStatic<DefaultResourceManager> resourceManagerFactory =
                        Mockito.mockStatic(DefaultResourceManager.class);
                MockedStatic<TableMetaCacheFactory> tableMetaFactory =
                        Mockito.mockStatic(TableMetaCacheFactory.class)) {
            undoFactory
                    .when(() -> UndoLogManagerFactory.getUndoLogManager(anyString()))
                    .thenReturn(undoLogManager);
            resourceManagerFactory.when(DefaultResourceManager::get).thenReturn(resourceManager);
            return new DataSourceProxy(dataSource);
        }
    }

    private DataSourceProxy createDataSourceProxyForDbType(String dbType) throws SQLException {
        String jdbcUrl = "jdbc:mock://example.invalid/test";
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(jdbcUrl);
        when(metaData.getUserName()).thenReturn("test_user");
        MySQLUndoLogManager undoLogManager = mock(MySQLUndoLogManager.class);
        when(undoLogManager.hasUndoLogTable(connection)).thenReturn(true);
        DefaultResourceManager resourceManager = mock(DefaultResourceManager.class);
        try (MockedStatic<JdbcUtils> jdbcUtils = Mockito.mockStatic(JdbcUtils.class);
                MockedStatic<UndoLogManagerFactory> undoFactory = Mockito.mockStatic(UndoLogManagerFactory.class);
                MockedStatic<DefaultResourceManager> resourceManagerFactory =
                        Mockito.mockStatic(DefaultResourceManager.class);
                MockedStatic<TableMetaCacheFactory> tableMetaFactory =
                        Mockito.mockStatic(TableMetaCacheFactory.class)) {
            jdbcUtils.when(() -> JdbcUtils.getDbType(jdbcUrl)).thenReturn(dbType);
            undoFactory
                    .when(() -> UndoLogManagerFactory.getUndoLogManager(anyString()))
                    .thenReturn(undoLogManager);
            resourceManagerFactory.when(DefaultResourceManager::get).thenReturn(resourceManager);
            return new DataSourceProxy(dataSource);
        }
    }

    @Test
    public void getResourceIdTest() throws SQLException, NoSuchFieldException, IllegalAccessException {
        // Disable 'DataSourceProxy.tableMetaExecutor' to prevent unit tests from being affected
        Field enableField = TableMetaCacheFactory.class.getDeclaredField("ENABLE_TABLE_META_CHECKER_ENABLE");
        enableField.setAccessible(true);
        enableField.set(null, false);

        final MockDriver mockDriver = new MockDriver();
        final String username = "username";
        final String jdbcUrl = "jdbc:mock:xxx";

        // create data source
        final DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl(jdbcUrl);
        dataSource.setDriver(mockDriver);
        dataSource.setUsername(username);
        dataSource.setPassword("password");

        // create data source proxy
        final DataSourceProxy proxy = getDataSourceProxy(dataSource);

        // get fields
        Field resourceIdField = proxy.getClass().getDeclaredField("resourceId");
        resourceIdField.setAccessible(true);
        Field dbTypeField = proxy.getClass().getDeclaredField("dbType");
        dbTypeField.setAccessible(true);
        Field userNameField = proxy.getClass().getDeclaredField("userName");
        userNameField.setAccessible(true);
        Field jdbcUrlField = proxy.getClass().getDeclaredField("jdbcUrl");
        jdbcUrlField.setAccessible(true);

        // set userName
        String userNameFromMetaData = dataSource.getConnection().getMetaData().getUserName();
        Assertions.assertEquals(userNameFromMetaData, username);
        userNameField.set(proxy, username);

        // case: dbType = oracle
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.ORACLE);
            Assertions.assertEquals(
                    "jdbc:mock:xxx/username", proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));
        }

        // case: dbType = postgresql
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.POSTGRESQL);
            Assertions.assertEquals(jdbcUrl, proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));

            resourceIdField.set(proxy, null);
            jdbcUrlField.set(proxy, "jdbc:postgresql://mock/postgresql?xxx=1111&currentSchema=schema1,schema2&yyy=1");
            Assertions.assertEquals(
                    "jdbc:postgresql://mock/postgresql?currentSchema=schema1!schema2",
                    proxy.getResourceId(),
                    "dbType=" + dbTypeField.get(proxy));

            resourceIdField.set(proxy, null);
            jdbcUrlField.set(
                    proxy,
                    "jdbc:postgresql://192.168.1.123:30100,192.168.1.124:30100?xxx=1111&currentSchema=schema1,schema2&yyy=1");
            Assertions.assertEquals(
                    "jdbc:postgresql://192.168.1.123:30100|192.168.1.124:30100?currentSchema=schema1!schema2",
                    proxy.getResourceId(),
                    "dbType=" + dbTypeField.get(proxy));

            jdbcUrlField.set(proxy, jdbcUrl);
        }

        // case: dbType = oceanbase
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.OCEANBASE);
            jdbcUrlField.set(proxy, "jdbc:oceanbase://example.invalid:2881/seata?useSSL=false");
            userNameField.set(proxy, "test_user@test_tenant#test_cluster");
            Assertions.assertEquals(
                    "jdbc:oceanbase://example.invalid:2881/seata/test_tenant#test_cluster",
                    proxy.getResourceId(),
                    "dbType=" + dbTypeField.get(proxy));
            jdbcUrlField.set(proxy, jdbcUrl);
            userNameField.set(proxy, username);
        }

        // case: dbType = dm
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.DM);
            Assertions.assertEquals(jdbcUrl, proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));

            resourceIdField.set(proxy, null);
            jdbcUrlField.set(proxy, "jdbc:dm://mock/dm?xxx=1111&schema=schema1");
            Assertions.assertEquals(
                    "jdbc:dm://mock/dm?schema=schema1", proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));
            jdbcUrlField.set(proxy, jdbcUrl);
        }

        // case: dbType = mysql
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.MYSQL);
            Assertions.assertEquals(jdbcUrl, proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));

            resourceIdField.set(proxy, null);
            jdbcUrlField.set(
                    proxy, "jdbc:mysql:loadbalance://192.168.100.2:3306,192.168.100.3:3306,192.168.100.1:3306/seata");
            Assertions.assertEquals(
                    "jdbc:mysql:loadbalance://192.168.100.2:3306|192.168.100.3:3306|192.168.100.1:3306/seata",
                    proxy.getResourceId(),
                    "dbType=" + dbTypeField.get(proxy));
            jdbcUrlField.set(proxy, jdbcUrl);
        }

        // case: dbType = sqlserver
        {
            resourceIdField.set(proxy, null);
            dbTypeField.set(proxy, org.apache.seata.sqlparser.util.JdbcConstants.SQLSERVER);
            Assertions.assertEquals(jdbcUrl, proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));

            resourceIdField.set(proxy, null);
            jdbcUrlField.set(proxy, "jdbc:mock:xxx;database=test");
            Assertions.assertEquals(
                    "jdbc:mock:xxx;database=test", proxy.getResourceId(), "dbType=" + dbTypeField.get(proxy));
            jdbcUrlField.set(proxy, jdbcUrl);
        }
    }

    // to skip the db & undolog table check
    public static DataSourceProxy getDataSourceProxy(DataSource dataSource) {
        try (MockedStatic<UndoLogManagerFactory> undoLogManagerFactoryMockedStatic =
                Mockito.mockStatic(UndoLogManagerFactory.class)) {
            MySQLUndoLogManager mysqlUndoLogManager = mock(MySQLUndoLogManager.class);
            undoLogManagerFactoryMockedStatic
                    .when(() -> UndoLogManagerFactory.getUndoLogManager(anyString()))
                    .thenReturn(mysqlUndoLogManager);

            doReturn(true).when(mysqlUndoLogManager).hasUndoLogTable(any(Connection.class));

            // create data source proxy
            return new DataSourceProxy(dataSource);
        }
    }

    @Test
    public void testCloseRemovesResource() throws Exception {
        final MockDriver mockDriver = new MockDriver();
        final String username = "username";
        final String jdbcUrl = "jdbc:mock:xxx";

        final DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl(jdbcUrl);
        dataSource.setDriver(mockDriver);
        dataSource.setUsername(username);
        dataSource.setPassword("password");

        DataSourceProxy proxy = getDataSourceProxy(dataSource);
        try (MockedStatic<DefaultResourceManager> drmStatic = Mockito.mockStatic(DefaultResourceManager.class);
                MockedStatic<TableMetaCacheFactory> tmcfStatic = Mockito.mockStatic(TableMetaCacheFactory.class)) {
            DefaultResourceManager drm = Mockito.mock(DefaultResourceManager.class);
            drmStatic.when(DefaultResourceManager::get).thenReturn(drm);

            proxy.close();

            verify(drm).unregisterResource(proxy);
            tmcfStatic.verify(() -> TableMetaCacheFactory.shutdown(proxy.getResourceId()));
        }
    }

    @Test
    public void testCloseRemovesResourceFromManager() throws Exception {
        final MockDriver mockDriver = new MockDriver();
        final String username = "username";
        final String jdbcUrl = "jdbc:mock:xxx";

        final DruidDataSource dataSource = new DruidDataSource();
        dataSource.setUrl(jdbcUrl);
        dataSource.setDriver(mockDriver);
        dataSource.setUsername(username);
        dataSource.setPassword("password");

        DataSourceProxy proxy = getDataSourceProxy(dataSource);

        ResourceManager atManager = DefaultResourceManager.get().getResourceManager(BranchType.AT);

        // Ensure it's registered
        Assertions.assertNotNull(atManager.getManagedResources().get(proxy.getResourceId()));

        proxy.close();

        // Ensure it's unregistered
        Assertions.assertNull(atManager.getManagedResources().get(proxy.getResourceId()));
    }
}
