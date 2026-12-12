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

import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.rm.datasource.util.JdbcUtils;
import org.apache.seata.rm.datasource.util.XAUtils;
import org.apache.seata.sqlparser.util.JdbcConstants;

import javax.sql.DataSource;
import javax.sql.XAConnection;
import javax.sql.XADataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * DataSource proxy to wrap a XADataSource.
 *
 */
public class DataSourceProxyXANative extends AbstractDataSourceProxyXA {

    private XADataSource xaDataSource;

    public DataSourceProxyXANative(XADataSource dataSource) {
        this(dataSource, DEFAULT_RESOURCE_GROUP_ID);
    }

    public DataSourceProxyXANative(XADataSource dataSource, String resourceGroupId) {
        if (dataSource instanceof DataSource) {
            this.dataSource = (DataSource) dataSource;
        }
        this.xaDataSource = dataSource;
        this.branchType = BranchType.XA;
        JdbcUtils.initXADataSourceResource(this, dataSource, resourceGroupId);
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (isOceanBase() && dataSource != null) {
            return getOceanBaseConnectionProxy(dataSource.getConnection());
        }
        XAConnection xaConnection = xaDataSource.getXAConnection();
        return getConnectionProxy(xaConnection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        if (isOceanBase() && dataSource != null) {
            return getOceanBaseConnectionProxy(dataSource.getConnection(username, password));
        }
        XAConnection xaConnection = xaDataSource.getXAConnection(username, password);
        return getConnectionProxy(xaConnection);
    }

    protected Connection getConnectionProxy(XAConnection xaConnection) throws SQLException {
        Connection connection = xaConnection.getConnection();
        return getConnectionProxy(connection, xaConnection);
    }

    private Connection getOceanBaseConnectionProxy(Connection connection) throws SQLException {
        try {
            Connection physicalConnection = connection.unwrap(Connection.class);
            XAConnection xaConnection = XAUtils.createXAConnection(physicalConnection, this);
            return getConnectionProxy(connection, xaConnection);
        } catch (SQLException | RuntimeException e) {
            try {
                connection.close();
            } catch (SQLException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }
    }

    private Connection getConnectionProxy(Connection connection, XAConnection xaConnection) throws SQLException {
        ConnectionProxyXA connectionProxyXA =
                new ConnectionProxyXA(connection, xaConnection, this, RootContext.getXID());
        connectionProxyXA.init();
        return connectionProxyXA;
    }

    private boolean isOceanBase() {
        return JdbcConstants.OCEANBASE.equals(dbType) || JdbcConstants.OCEANBASE_ORACLE.equals(dbType);
    }

    @Override
    protected Connection getConnectionProxyXA() throws SQLException {
        return getConnection();
    }
}
