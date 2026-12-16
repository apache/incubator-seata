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
package org.apache.seata.rm.datasource.util;

import org.apache.seata.rm.BaseDataSourceResource;
import org.apache.seata.rm.DefaultResourceManager;
import org.apache.seata.sqlparser.util.DbTypeParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import javax.sql.DataSource;
import javax.sql.XAConnection;
import javax.sql.XADataSource;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class JdbcUtilsTest {

    private static final String MYSQL_URL = "jdbc:mysql://localhost:3306/test";
    private static final String MYSQL_URL_WITH_PARAMS =
            "jdbc:mysql://localhost:3306/test?useSSL=false&serverTimezone=UTC";
    private static final String ORACLE_URL = "jdbc:oracle:thin:@localhost:1521:orcl";
    private static final String POSTGRESQL_URL = "jdbc:postgresql://localhost:5432/test";
    private static final String H2_URL = "jdbc:h2:mem:test";
    private static final String OCEANBASE_URL = "jdbc:oceanbase://localhost:2881/test";

    private MockedStatic<DefaultResourceManager> mockedResourceManager;
    private DefaultResourceManager resourceManager;

    @BeforeEach
    public void setUp() {
        resourceManager = mock(DefaultResourceManager.class);
        mockedResourceManager = Mockito.mockStatic(DefaultResourceManager.class);
        mockedResourceManager.when(DefaultResourceManager::get).thenReturn(resourceManager);
    }

    @AfterEach
    public void tearDown() {
        if (mockedResourceManager != null) {
            mockedResourceManager.close();
        }
    }

    @Test
    public void testDbTypeParserLoading() {
        DbTypeParser dbTypeParser = JdbcUtils.getDbTypeParser();
        Assertions.assertNotNull(dbTypeParser);
    }

    @Test
    public void testDbTypeParserSingletonPattern() {
        DbTypeParser first = JdbcUtils.getDbTypeParser();
        DbTypeParser second = JdbcUtils.getDbTypeParser();
        assertSame(first, second, "DbTypeParser should be singleton");
    }

    @Test
    public void testGetDbTypeWithMySQLUrl() {
        String dbType = JdbcUtils.getDbType(MYSQL_URL);
        assertEquals("mysql", dbType);
    }

    @Test
    public void testGetDbTypeWithOracleUrl() {
        String dbType = JdbcUtils.getDbType(ORACLE_URL);
        assertEquals("oracle", dbType);
    }

    @Test
    public void testGetDbTypeWithPostgreSQLUrl() {
        String dbType = JdbcUtils.getDbType(POSTGRESQL_URL);
        assertEquals("postgresql", dbType);
    }

    @Test
    public void testGetDbTypeWithH2Url() {
        String dbType = JdbcUtils.getDbType(H2_URL);
        assertEquals("h2", dbType);
    }

    @Test
    public void testBuildResourceIdWithQueryString() {
        String resourceId = JdbcUtils.buildResourceId(MYSQL_URL_WITH_PARAMS);
        assertEquals(MYSQL_URL, resourceId, "Should remove query string");
    }

    @Test
    public void testBuildResourceIdWithoutQueryString() {
        String resourceId = JdbcUtils.buildResourceId(MYSQL_URL);
        assertEquals(MYSQL_URL, resourceId, "Should keep URL unchanged");
    }

    @Test
    public void testBuildResourceIdWithEmptyQueryString() {
        String urlWithEmptyQuery = "jdbc:mysql://localhost:3306/test?";
        String resourceId = JdbcUtils.buildResourceId(urlWithEmptyQuery);
        assertEquals(MYSQL_URL, resourceId, "Should remove trailing question mark");
    }

    @Test
    public void testBuildResourceIdWithMultipleQuestionMarks() {
        String urlWithMultiple = "jdbc:mysql://localhost:3306/test?param1=value1?param2=value2";
        String resourceId = JdbcUtils.buildResourceId(urlWithMultiple);
        assertEquals(MYSQL_URL, resourceId, "Should remove from first question mark");
    }

    @Test
    public void testBuildOceanBaseResourceIdUsesTenantIdentityInsteadOfLogin() {
        String writerResourceId =
                JdbcUtils.buildResourceId(OCEANBASE_URL + "?useSSL=false", "oceanbase", "writer@app_tenant#cluster");
        String batchResourceId =
                JdbcUtils.buildResourceId(OCEANBASE_URL + "?useSSL=false", "oceanbase", "batch@app_tenant#cluster");

        assertEquals(OCEANBASE_URL + "/app_tenant#cluster", writerResourceId);
        assertEquals(writerResourceId, batchResourceId);
        assertNotEquals(
                writerResourceId,
                JdbcUtils.buildResourceId(
                        OCEANBASE_URL + "?useSSL=false", "oceanbase", "writer@another_tenant#cluster"));
    }

    @Test
    public void testBuildNonOceanBaseResourceIdDoesNotIncludeUserName() {
        String resourceId = JdbcUtils.buildResourceId(MYSQL_URL_WITH_PARAMS, "mysql", "app_user");

        assertEquals(MYSQL_URL, resourceId);
    }

    @Test
    public void testBuildOceanBaseResourceIdRequiresTenantIdentity() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", ""));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user"));
        assertEquals(
                OCEANBASE_URL + "/oracle_tenant",
                JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase_oracle", "app_user@oracle_tenant"));
    }

    @Test
    public void testBuildOceanBaseResourceIdSupportsDocumentedProxyLoginFormats() {
        String expectedResourceId = OCEANBASE_URL + "/tenant#cluster";
        assertEquals(
                expectedResourceId, JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user@tenant#cluster"));
        assertEquals(
                expectedResourceId, JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster:tenant:app_user"));
        assertEquals(
                expectedResourceId, JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster-tenant-app_user"));
        assertEquals(
                expectedResourceId, JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster.tenant.app_user"));
    }

    @Test
    public void testBuildOceanBaseResourceIdRejectsIncompleteProxyLoginFormats() {
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user@"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster::app_user"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster:tenant:"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "cluster:tenant:app_user:extra"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user@#cluster"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user@tenant#"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.buildResourceId(OCEANBASE_URL, "oceanbase", "app_user@tenant#cluster#extra"));
    }

    @Test
    public void testLoadDriverWithValidH2Driver() throws SQLException {
        Driver driver = JdbcUtils.loadDriver("org.h2.Driver");
        assertNotNull(driver, "Should load H2 driver successfully");
        assertTrue(driver instanceof org.h2.Driver);
    }

    @Test
    public void testLoadDriverWithInvalidDriverClass() {
        SQLException exception = assertThrows(SQLException.class, () -> {
            JdbcUtils.loadDriver("com.invalid.NonExistentDriver");
        });
        assertNotNull(exception.getCause());
        assertTrue(exception.getCause() instanceof ClassNotFoundException);
    }

    @Test
    public void testLoadDriverWithNullClassName() {
        assertThrows(Exception.class, () -> {
            JdbcUtils.loadDriver(null);
        });
    }

    @Test
    public void testLoadDriverWithEmptyClassName() {
        assertThrows(Exception.class, () -> {
            JdbcUtils.loadDriver("");
        });
    }

    @Test
    public void testInitDataSourceResourceSuccess() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(MYSQL_URL_WITH_PARAMS);

        JdbcUtils.initDataSourceResource(resource, dataSource, "test-group");

        verify(resource).setResourceGroupId("test-group");
        verify(resource).setResourceId(MYSQL_URL);
        verify(resource).setDbType("mysql");
        verify(resource).setDriver(any(Driver.class));
        verify(resourceManager).registerResource(resource);
        verify(connection).close();
    }

    @Test
    public void testInitOceanBaseDataSourceResourceIncludesTenantIdentity() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(OCEANBASE_URL);
        when(metaData.getUserName()).thenReturn("app_user@app_tenant#cluster");

        JdbcUtils.initDataSourceResource(resource, dataSource, "test-group");

        verify(resource).setResourceId(OCEANBASE_URL + "/app_tenant#cluster");
        verify(resource).setDbType("oceanbase");
        verify(resource).setDriver(any(Driver.class));
        verify(resourceManager).registerResource(resource);
        verify(connection).close();
    }

    @Test
    public void testInitOceanBaseDataSourceResourceRejectsMissingTenantIdentity() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(OCEANBASE_URL);
        when(metaData.getUserName()).thenReturn("app_user");

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUtils.initDataSourceResource(resource, dataSource, "test-group"));

        assertTrue(error.getMessage().contains("tenant identity"));
        verify(resourceManager, never()).registerResource(any());
        verify(connection).close();
    }

    @Test
    public void testInitDataSourceResourceWithSQLException() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(dataSource.getConnection()).thenThrow(new SQLException("Connection failed"));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            JdbcUtils.initDataSourceResource(resource, dataSource, "test-group");
        });

        assertTrue(exception.getMessage().contains("can not init DataSourceResource"));
        assertNotNull(exception.getCause());
        assertTrue(exception.getCause() instanceof SQLException);
        verify(resource).setResourceGroupId("test-group");
        verify(resourceManager, never()).registerResource(any());
    }

    @Test
    public void testInitDataSourceResourceWithNullMetaData() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(null);

        assertThrows(Exception.class, () -> {
            JdbcUtils.initDataSourceResource(resource, dataSource, "test-group");
        });

        verify(connection).close();
    }

    @Test
    public void testInitXADataSourceResourceSuccess() throws SQLException {
        XADataSource xaDataSource = mock(XADataSource.class);
        XAConnection xaConnection = mock(XAConnection.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(xaDataSource.getXAConnection()).thenReturn(xaConnection);
        when(xaConnection.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(H2_URL);

        JdbcUtils.initXADataSourceResource(resource, xaDataSource, "xa-group");

        verify(resource).setResourceGroupId("xa-group");
        verify(resource).setResourceId(H2_URL);
        verify(resource).setDbType("h2");
        verify(resource).setDriver(any(Driver.class));
        verify(resourceManager).registerResource(resource);
        verify(connection).close();
        verify(xaConnection).close();
    }

    @Test
    public void testInitOceanBaseXADataSourceResourceUsesTenantIdentity() throws SQLException {
        XADataSource xaDataSource = mock(XADataSource.class);
        XAConnection xaConnection = mock(XAConnection.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);
        when(xaDataSource.getXAConnection()).thenReturn(xaConnection);
        when(xaConnection.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(OCEANBASE_URL);
        when(metaData.getUserName()).thenReturn("app_user@app_tenant#cluster");

        JdbcUtils.initXADataSourceResource(resource, xaDataSource, "xa-group");

        verify(resource).setResourceId(OCEANBASE_URL + "/app_tenant#cluster");
        verify(resource).setDbType("oceanbase");
        verify(resourceManager).registerResource(resource);
        verify(connection).close();
        verify(xaConnection).close();
    }

    @Test
    public void testInitXADataSourceResourceWithSQLException() throws SQLException {
        XADataSource xaDataSource = mock(XADataSource.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(xaDataSource.getXAConnection()).thenThrow(new SQLException("XA connection failed"));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            JdbcUtils.initXADataSourceResource(resource, xaDataSource, "xa-group");
        });

        assertTrue(exception.getMessage().contains("can not get XAConnection"));
        assertNotNull(exception.getCause());
        assertTrue(exception.getCause() instanceof SQLException);
        verify(resource).setResourceGroupId("xa-group");
        verify(resourceManager, never()).registerResource(any());
    }

    @Test
    public void testInitXADataSourceResourceWithNullXAConnection() throws SQLException {
        XADataSource xaDataSource = mock(XADataSource.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(xaDataSource.getXAConnection()).thenReturn(null);

        assertThrows(Exception.class, () -> {
            JdbcUtils.initXADataSourceResource(resource, xaDataSource, "xa-group");
        });

        verify(resource).setResourceGroupId("xa-group");
        verify(resourceManager, never()).registerResource(any());
    }

    @Test
    public void testInitXADataSourceResourceEnsuresConnectionClosed() throws SQLException {
        XADataSource xaDataSource = mock(XADataSource.class);
        XAConnection xaConnection = mock(XAConnection.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        BaseDataSourceResource resource = mock(BaseDataSourceResource.class);

        when(xaDataSource.getXAConnection()).thenReturn(xaConnection);
        when(xaConnection.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(H2_URL);
        doThrow(new SQLException("Close failed")).when(xaConnection).close();

        try {
            JdbcUtils.initXADataSourceResource(resource, xaDataSource, "xa-group");
        } catch (Exception e) {
            // Expected
        }

        verify(connection).close();
        verify(xaConnection).close();
    }

    @Test
    public void testGetTargetSqlTypeKeepsValuesInsideSignedRange() {
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType((byte) 127, Types.TINYINT));
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType((byte) -128, Types.TINYINT));
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType((short) 127, Types.TINYINT));
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType(127, Types.TINYINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType((short) 32767, Types.SMALLINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType((short) -32768, Types.SMALLINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType(32767, Types.SMALLINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(2147483647, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(-2147483648, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(2147483647L, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(-2147483648L, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType((byte) 5, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType((short) 5, Types.INTEGER));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(5, Types.INTEGER));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(Long.MAX_VALUE, Types.BIGINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(Long.MIN_VALUE, Types.BIGINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(BigInteger.valueOf(Long.MAX_VALUE), Types.BIGINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(BigInteger.valueOf(Long.MIN_VALUE), Types.BIGINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(0, Types.INTEGER));
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType((byte) -1, Types.TINYINT));
    }

    @Test
    public void testGetTargetSqlTypeWidensByEachIntegerRange() {
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType((short) 128, Types.TINYINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType(128, Types.TINYINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType(255, Types.TINYINT));
        assertEquals(Types.SMALLINT, JdbcUtils.getTargetSqlType(-129, Types.TINYINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(32768, Types.TINYINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(32768, Types.SMALLINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(65535, Types.SMALLINT));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(-32769, Types.SMALLINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(2147483648L, Types.TINYINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(2147483648L, Types.SMALLINT));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(2147483648L, Types.INTEGER));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(4294967295L, Types.INTEGER));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(-2147483649L, Types.INTEGER));
        assertEquals(Types.BIGINT, JdbcUtils.getTargetSqlType(BigInteger.valueOf(4294967295L), Types.INTEGER));
        BigInteger unsignedBigint = new BigInteger("9223372036854775808");
        BigInteger maxUnsignedBigint = new BigInteger("18446744073709551615");
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(unsignedBigint, Types.TINYINT));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(unsignedBigint, Types.SMALLINT));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(unsignedBigint, Types.INTEGER));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(unsignedBigint, Types.BIGINT));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(maxUnsignedBigint, Types.BIGINT));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(maxUnsignedBigint, Types.INTEGER));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(new BigInteger("-9223372036854775809"), Types.BIGINT));
    }

    @Test
    public void testGetTargetSqlTypeLeavesNonIntegralValuesAndTypes() {
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(null, Types.INTEGER));
        assertEquals(Types.TINYINT, JdbcUtils.getTargetSqlType("255", Types.TINYINT));
        assertEquals(Types.VARCHAR, JdbcUtils.getTargetSqlType(4294967295L, Types.VARCHAR));
        assertEquals(Types.DECIMAL, JdbcUtils.getTargetSqlType(new BigInteger("18446744073709551615"), Types.DECIMAL));
        assertEquals(Types.INTEGER, JdbcUtils.getTargetSqlType(1.5d, Types.INTEGER));
    }

    @Test
    public void testSetObjectUsesWidenedTargetSqlType() throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        BigInteger unsignedBigint = new BigInteger("9223372036854775808");
        JdbcUtils.setObject(ps, 1, 255, Types.TINYINT);
        JdbcUtils.setObject(ps, 2, 65535, Types.SMALLINT);
        JdbcUtils.setObject(ps, 3, 4294967295L, Types.INTEGER);
        JdbcUtils.setObject(ps, 4, unsignedBigint, Types.BIGINT);
        JdbcUtils.setObject(ps, 5, 5L, Types.INTEGER);
        JdbcUtils.setObject(ps, 6, (byte) 7, Types.TINYINT);
        verify(ps).setObject(1, 255, Types.SMALLINT);
        verify(ps).setObject(2, 65535, Types.INTEGER);
        verify(ps).setObject(3, 4294967295L, Types.BIGINT);
        verify(ps).setObject(4, unsignedBigint, Types.DECIMAL);
        verify(ps).setObject(5, 5L, Types.INTEGER);
        verify(ps).setObject(6, (byte) 7, Types.TINYINT);
    }
}
