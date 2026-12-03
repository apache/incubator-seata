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

import com.alibaba.druid.util.JdbcUtils;
import com.alibaba.druid.util.MySqlUtils;
import com.alibaba.druid.util.PGUtils;
import org.apache.seata.rm.BaseDataSourceResource;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.XAConnection;
import javax.transaction.xa.XAException;
import java.lang.reflect.Constructor;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class XAUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(XAUtils.class);

    private static final String MARIADB_3X_XA_CONNECTION_CLASS = "org.mariadb.jdbc.MariaDbPooledConnection";
    private static final String MARIADB_PRE3X_XA_CONNECTION_CLASS = "org.mariadb.jdbc.MariaXaConnection";
    private static final String OCEANBASE_COMPATIBILITY_MODE_SQL = "SHOW VARIABLES LIKE 'ob_compatibility_mode'";
    private static final String OCEANBASE_MYSQL_XA_CONNECTION_CLASS =
            "com.oceanbase.jdbc.jdbc2.optional.JDBC4MysqlXAConnection";
    private static final String OCEANBASE_ORACLE_XA_CONNECTION_CLASS = "com.oceanbase.jdbc.OceanBaseXaConnection";

    public static String getDbType(String jdbcUrl, String driverClassName) {
        return JdbcUtils.getDbType(jdbcUrl, driverClassName);
    }

    public static XAConnection createXAConnection(Connection physicalConn, BaseDataSourceResource dataSourceResource)
            throws SQLException {
        return createXAConnection(physicalConn, dataSourceResource.getDriver(), dataSourceResource.getDbType());
    }

    public static XAConnection createXAConnection(Connection physicalConn, Driver driver, String dbType)
            throws SQLException {
        if (JdbcConstants.MYSQL.equals(dbType)) {
            return MySqlUtils.createXAConnection(driver, physicalConn);
        } else {
            try {
                switch (dbType) {
                    case JdbcConstants.ORACLE:
                        // https://github.com/alibaba/druid/issues/3707
                        // before Druid issue fixed, just make ORACLE XA connection in my way.
                        // return OracleUtils.OracleXAConnection(physicalConn);
                        String physicalConnClassName = physicalConn.getClass().getName();
                        if ("oracle.jdbc.driver.T4CConnection".equals(physicalConnClassName)) {
                            return createXAConnection(physicalConn, "oracle.jdbc.driver.T4CXAConnection", dbType);
                        } else {
                            return createXAConnection(physicalConn, "oracle.jdbc.xa.client.OracleXAConnection", dbType);
                        }
                    case JdbcConstants.MARIADB:
                        try {
                            return createXAConnection(physicalConn, MARIADB_3X_XA_CONNECTION_CLASS, dbType);
                        } catch (Exception e) {
                            LOGGER.warn("Failed to create MariaDB 3.x XA Connection, try pre-3.x version", e);
                            return createXAConnection(physicalConn, MARIADB_PRE3X_XA_CONNECTION_CLASS, dbType);
                        }
                    case JdbcConstants.POSTGRESQL:
                        return PGUtils.createXAConnection(physicalConn);
                    case JdbcConstants.OCEANBASE:
                        return createOceanBaseXAConnection(physicalConn);
                    case JdbcConstants.OCEANBASE_ORACLE:
                        return createXAConnection(
                                physicalConn, OCEANBASE_ORACLE_XA_CONNECTION_CLASS, JdbcConstants.OCEANBASE_ORACLE);
                    case JdbcConstants.KINGBASE:
                        return createXAConnection(physicalConn, "com.kingbase8.xa.KBXAConnection", dbType);
                    case JdbcConstants.OSCAR:
                        return createXAConnection(physicalConn, "com.oscar.xa.Jdbc3XAConnection", dbType);
                    case JdbcConstants.DM:
                        return createXAConnection(physicalConn, "dm.jdbc.driver.DmdbXAConnection", dbType);
                    default:
                        throw new SQLException("xa not support dbType: " + dbType);
                }
            } catch (Exception xae) {
                throw new SQLException("create xaConnection error", xae);
            }
        }
    }

    private static XAConnection createOceanBaseXAConnection(Connection physicalConnection)
            throws XAException, SQLException {
        try (PreparedStatement statement = physicalConnection.prepareStatement(OCEANBASE_COMPATIBILITY_MODE_SQL);
                ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                throw new SQLException("OceanBase compatibility mode is unavailable");
            }
            String compatibilityMode = resultSet.getString(2);
            if (JdbcConstants.MYSQL.equalsIgnoreCase(compatibilityMode)) {
                return createXAConnection(
                        physicalConnection, OCEANBASE_MYSQL_XA_CONNECTION_CLASS, JdbcConstants.OCEANBASE);
            }
            if (JdbcConstants.ORACLE.equalsIgnoreCase(compatibilityMode)) {
                return createXAConnection(
                        physicalConnection, OCEANBASE_ORACLE_XA_CONNECTION_CLASS, JdbcConstants.OCEANBASE_ORACLE);
            }
            throw new SQLException("Unsupported OceanBase compatibility mode: " + compatibilityMode);
        }
    }

    private static XAConnection createXAConnection(
            Connection physicalConnection, String xaConnectionClassName, String dbType)
            throws XAException, SQLException {
        try {
            Class<?> xaConnectionClass = Class.forName(xaConnectionClassName);
            Constructor<XAConnection> constructor = getConstructorByDBType(xaConnectionClass, dbType);
            if (constructor == null) {
                throw new SQLException("xa not support dbType: " + dbType);
            }
            constructor.setAccessible(true);
            List<Object> params = getInitargsByDBType(dbType, physicalConnection);
            return constructor.newInstance(params.toArray(new Object[0]));
        } catch (Exception e) {
            LOGGER.warn("Failed to create XA Connection " + xaConnectionClassName + " on " + physicalConnection);
            if (e instanceof XAException) {
                throw (XAException) e;
            } else {
                throw new SQLException(e);
            }
        }
    }

    private static Constructor<XAConnection> getConstructorByDBType(Class xaConnectionClass, String dbType)
            throws SQLException {
        try {
            switch (dbType) {
                case JdbcConstants.ORACLE:
                    return xaConnectionClass.getConstructor(Connection.class);
                case JdbcConstants.MARIADB:
                    if ("org.mariadb.jdbc.MariaXaConnection".equals(xaConnectionClass.getName())) {
                        Class<?> mariaDbConnectionClass = Class.forName("org.mariadb.jdbc.MariaDbConnection");
                        return xaConnectionClass.getConstructor(mariaDbConnectionClass);
                    } else {
                        return xaConnectionClass.getConstructor(Connection.class);
                    }
                case JdbcConstants.OCEANBASE:
                case JdbcConstants.OCEANBASE_ORACLE:
                    Class<?> oceanBaseConnectionClass = Class.forName("com.oceanbase.jdbc.OceanBaseConnection");
                    return xaConnectionClass.getConstructor(oceanBaseConnectionClass);
                case JdbcConstants.KINGBASE:
                    Class<?> kingbaseConnectionClass = Class.forName("com.kingbase8.core.BaseConnection");
                    return xaConnectionClass.getConstructor(kingbaseConnectionClass);
                case JdbcConstants.DM:
                    return xaConnectionClass.getConstructor(Connection.class);
                case JdbcConstants.OSCAR:
                    return xaConnectionClass.getConstructor(Connection.class);
                default:
                    throw new SQLException("xa reflect not support dbType: " + dbType);
            }
        } catch (Exception e) {
            throw new SQLException(e);
        }
    }

    private static <T> List<T> getInitargsByDBType(String dbType, Object... params) throws SQLException {
        List result = new ArrayList<>();
        if (params.length == 0) {
            return null;
        }
        if (!(params[0] instanceof Connection)) {
            throw new SQLException("not support params: " + Arrays.toString(params));
        }

        try {
            switch (dbType) {
                case JdbcConstants.ORACLE:
                    result.add(params[0]);
                    return result;
                case JdbcConstants.OCEANBASE:
                case JdbcConstants.OCEANBASE_ORACLE:
                    Class<?> oceanBaseConnectionClass = Class.forName("com.oceanbase.jdbc.OceanBaseConnection");
                    Connection connection = (Connection) params[0];
                    if (!oceanBaseConnectionClass.isInstance(connection)) {
                        connection = connection.unwrap(oceanBaseConnectionClass.asSubclass(Connection.class));
                    }
                    result.add(oceanBaseConnectionClass.cast(connection));
                    return (List<T>) result;
                case JdbcConstants.KINGBASE:
                    result.add(params[0]);
                    return result;
                case JdbcConstants.OSCAR:
                    result.add(params[0]);
                    return result;
                case JdbcConstants.MARIADB:
                    result.add(params[0]);
                    return (List<T>) result;
                case JdbcConstants.DM:
                    Class<?> dmConnectionClass = Class.forName("dm.jdbc.driver.DmdbConnection");
                    if (dmConnectionClass.isInstance(params[0])) {
                        result.add(dmConnectionClass.cast(params[0]));
                        return (List<T>) result;
                    }
                    throw new SQLException("xa reflect not support dbType: " + dbType);
                default:
                    throw new SQLException("xa reflect not support dbType: " + dbType);
            }
        } catch (Exception e) {
            throw new SQLException(e);
        }
    }
}
