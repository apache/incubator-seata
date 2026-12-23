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

import org.apache.seata.common.loader.EnhancedServiceLoader;
import org.apache.seata.common.lock.ResourceLock;
import org.apache.seata.rm.BaseDataSourceResource;
import org.apache.seata.rm.DefaultResourceManager;
import org.apache.seata.sqlparser.SqlParserType;
import org.apache.seata.sqlparser.util.DbTypeParser;
import org.apache.seata.sqlparser.util.JdbcConstants;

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

public final class JdbcUtils {

    private static volatile DbTypeParser dbTypeParser;
    private static final ResourceLock RESOURCE_LOCK = new ResourceLock();

    static DbTypeParser getDbTypeParser() {
        if (dbTypeParser == null) {
            try (ResourceLock ignored = RESOURCE_LOCK.obtain()) {
                if (dbTypeParser == null) {
                    dbTypeParser = EnhancedServiceLoader.load(DbTypeParser.class, SqlParserType.SQL_PARSER_TYPE_DRUID);
                }
            }
        }
        return dbTypeParser;
    }

    private JdbcUtils() {}

    public static String getDbType(String jdbcUrl) {
        return getDbTypeParser().parseFromJdbcUrl(jdbcUrl).toLowerCase();
    }

    /**
     * Init a DataSourceResource instance with DataSource instance and given resource group ID.
     *
     * @param dataSourceResource the DataSourceResource instance
     * @param dataSource the DataSource instance
     * @param resourceGroupId the given resource group ID
     */
    public static void initDataSourceResource(
            BaseDataSourceResource dataSourceResource, DataSource dataSource, String resourceGroupId) {
        dataSourceResource.setResourceGroupId(resourceGroupId);
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            String jdbcUrl = metaData.getURL();
            String dbType = JdbcUtils.getDbType(jdbcUrl);
            String userName = isOceanBase(dbType) ? metaData.getUserName() : null;
            dataSourceResource.setResourceId(buildResourceId(jdbcUrl, dbType, userName));
            String driverClassName = com.alibaba.druid.util.JdbcUtils.getDriverClassName(jdbcUrl);
            dataSourceResource.setDriver(loadDriver(driverClassName));
            dataSourceResource.setDbType(dbType);
        } catch (SQLException e) {
            throw new IllegalStateException("can not init DataSourceResource with " + dataSource, e);
        }
        DefaultResourceManager.get().registerResource(dataSourceResource);
    }

    public static void initXADataSourceResource(
            BaseDataSourceResource dataSourceResource, XADataSource dataSource, String resourceGroupId) {
        dataSourceResource.setResourceGroupId(resourceGroupId);
        try {
            XAConnection xaConnection = dataSource.getXAConnection();
            try (Connection connection = xaConnection.getConnection()) {
                DatabaseMetaData metaData = connection.getMetaData();
                String jdbcUrl = metaData.getURL();
                String dbType = JdbcUtils.getDbType(jdbcUrl);
                String userName = isOceanBase(dbType) ? metaData.getUserName() : null;
                dataSourceResource.setResourceId(buildResourceId(jdbcUrl, dbType, userName));
                String driverClassName = com.alibaba.druid.util.JdbcUtils.getDriverClassName(jdbcUrl);
                dataSourceResource.setDriver(loadDriver(driverClassName));
                dataSourceResource.setDbType(dbType);
            } finally {
                if (xaConnection != null) {
                    xaConnection.close();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("can not get XAConnection from DataSourceResource with " + dataSource, e);
        }
        DefaultResourceManager.get().registerResource(dataSourceResource);
    }

    public static String buildResourceId(String jdbcUrl) {
        if (jdbcUrl.contains("?")) {
            return jdbcUrl.substring(0, jdbcUrl.indexOf('?'));
        }
        return jdbcUrl;
    }

    /**
     * Build a resource ID and include the OceanBase tenant identity. Different OceanBase tenants can expose the same
     * host, port and schema, while different users in the same tenant still access the same resource.
     *
     * @param jdbcUrl JDBC URL
     * @param dbType database type
     * @param userName database login identity, including the tenant when supplied by the driver
     * @return resource ID
     */
    public static String buildResourceId(String jdbcUrl, String dbType, String userName) {
        String resourceId = buildResourceId(jdbcUrl);
        if (!isOceanBase(dbType)) {
            return resourceId;
        }

        String tenantIdentity = getOceanBaseTenantIdentity(userName);
        if (tenantIdentity == null) {
            throw new IllegalArgumentException(
                    "OceanBase tenant identity is unavailable from JDBC metadata; use a tenant-qualified login");
        }
        return resourceId + "/" + tenantIdentity;
    }

    private static String getOceanBaseTenantIdentity(String userName) {
        if (userName == null || userName.isEmpty()) {
            return null;
        }
        int tenantSeparator = userName.lastIndexOf('@');
        if (tenantSeparator >= 0 && tenantSeparator < userName.length() - 1) {
            return normalizeOceanBaseTenantAndCluster(userName.substring(tenantSeparator + 1));
        }

        String tenantIdentity = getOceanBaseTenantIdentity(userName, ':');
        if (tenantIdentity == null) {
            tenantIdentity = getOceanBaseTenantIdentity(userName, '-');
        }
        if (tenantIdentity == null) {
            tenantIdentity = getOceanBaseTenantIdentity(userName, '.');
        }
        return tenantIdentity;
    }

    private static String getOceanBaseTenantIdentity(String userName, char separator) {
        int firstSeparator = userName.indexOf(separator);
        int secondSeparator = userName.indexOf(separator, firstSeparator + 1);
        if (firstSeparator <= 0
                || secondSeparator <= firstSeparator + 1
                || secondSeparator == userName.length() - 1
                || userName.indexOf(separator, secondSeparator + 1) >= 0) {
            return null;
        }
        String cluster = userName.substring(0, firstSeparator);
        String tenant = userName.substring(firstSeparator + 1, secondSeparator);
        return tenant + "#" + cluster;
    }

    private static String normalizeOceanBaseTenantAndCluster(String tenantAndCluster) {
        int clusterSeparator = tenantAndCluster.indexOf('#');
        if (clusterSeparator < 0) {
            return tenantAndCluster;
        }
        if (clusterSeparator == 0
                || clusterSeparator == tenantAndCluster.length() - 1
                || tenantAndCluster.indexOf('#', clusterSeparator + 1) >= 0) {
            return null;
        }
        return tenantAndCluster;
    }

    private static boolean isOceanBase(String dbType) {
        return JdbcConstants.OCEANBASE.equals(dbType) || JdbcConstants.OCEANBASE_ORACLE.equals(dbType);
    }

    public static Driver loadDriver(String driverClassName) throws SQLException {
        Class<?> clazz = null;
        try {
            ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
            if (contextLoader != null) {
                clazz = contextLoader.loadClass(driverClassName);
            }
        } catch (ClassNotFoundException e) {
            // skip
        }

        if (clazz == null) {
            try {
                clazz = Class.forName(driverClassName);
            } catch (ClassNotFoundException e) {
                throw new SQLException(e.getMessage(), e);
            }
        }

        try {
            return (Driver) clazz.newInstance();
        } catch (IllegalAccessException | InstantiationException e) {
            throw new SQLException(e.getMessage(), e);
        }
    }

    /**
     * Set a parameter with the given JDBC type, widening the integer type when the value does not fit it.
     * <p>
     * MySQL reports unsigned integer columns as {@link Types#TINYINT}, {@link Types#SMALLINT},
     * {@link Types#INTEGER} or {@link Types#BIGINT}. A value above that signed range is read as {@link Byte},
     * {@link Short}, {@link Integer}, {@link Long} or {@link BigInteger}. Passing the column type to
     * {@code setObject} makes the driver narrow it, so {@code 4294967295} is sent as {@code -1}. The type is
     * widened to the narrowest of {@code SMALLINT}, {@code INTEGER}, {@code BIGINT} and {@code DECIMAL} that can
     * hold the value.
     *
     * @param ps the prepared statement
     * @param parameterIndex the parameter index
     * @param value the parameter value
     * @param targetSqlType the JDBC type of the column
     * @throws SQLException if the parameter cannot be set
     */
    public static void setObject(PreparedStatement ps, int parameterIndex, Object value, int targetSqlType)
            throws SQLException {
        ps.setObject(parameterIndex, value, getTargetSqlType(value, targetSqlType));
    }

    static int getTargetSqlType(Object value, int targetSqlType) {
        int signedBits = signedBits(targetSqlType);
        if (signedBits < 0) {
            return targetSqlType;
        }
        BigInteger number = toBigInteger(value);
        if (number == null) {
            return targetSqlType;
        }
        int bitLength = number.bitLength();
        if (bitLength <= signedBits) {
            return targetSqlType;
        }
        if (bitLength <= Short.SIZE - 1) {
            return Types.SMALLINT;
        }
        if (bitLength <= Integer.SIZE - 1) {
            return Types.INTEGER;
        }
        if (bitLength <= Long.SIZE - 1) {
            return Types.BIGINT;
        }
        return Types.DECIMAL;
    }

    /**
     * Signed magnitude of the JDBC integer type, excluding the sign bit. Negative when the type is not an integer.
     */
    private static int signedBits(int targetSqlType) {
        switch (targetSqlType) {
            case Types.TINYINT:
                return Byte.SIZE - 1;
            case Types.SMALLINT:
                return Short.SIZE - 1;
            case Types.INTEGER:
                return Integer.SIZE - 1;
            case Types.BIGINT:
                return Long.SIZE - 1;
            default:
                return -1;
        }
    }

    private static BigInteger toBigInteger(Object value) {
        if (value instanceof BigInteger) {
            return (BigInteger) value;
        }
        if (value instanceof Long) {
            return BigInteger.valueOf((Long) value);
        }
        if (value instanceof Integer) {
            return BigInteger.valueOf((Integer) value);
        }
        if (value instanceof Short) {
            return BigInteger.valueOf((Short) value);
        }
        if (value instanceof Byte) {
            return BigInteger.valueOf((Byte) value);
        }
        return null;
    }
}
