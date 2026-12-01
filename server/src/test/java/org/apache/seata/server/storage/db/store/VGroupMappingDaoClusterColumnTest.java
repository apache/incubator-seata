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
package org.apache.seata.server.storage.db.store;

import org.apache.seata.core.store.MappingDO;
import org.apache.seata.server.BaseSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VGroupMappingDaoClusterColumnTest extends BaseSpringBootTest {

    private DataSource source;

    private Connection connection;

    private PreparedStatement statement;

    @BeforeEach
    void open() throws Exception {
        source = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
    }

    @Test
    void clusterColumnIsQuotedOnOracle() throws Exception {
        mockDatabaseProductName("Oracle");

        VGroupMappingDataBaseDAO dao = new VGroupMappingDataBaseDAO(source);
        MappingDO mapping = new MappingDO();
        mapping.setVGroup("payments");
        mapping.setNamespace("tenant");
        mapping.setCluster("east");
        assertTrue(dao.insertMappingDO(mapping));
        verify(connection)
                .prepareStatement("INSERT INTO vgroup_table (vgroup,namespace, \"cluster\") VALUES (?, ?, ?)");
    }

    @Test
    void clusterColumnStaysUnquotedOnOtherDatabases() throws Exception {
        mockDatabaseProductName("MySQL");

        VGroupMappingDataBaseDAO dao = new VGroupMappingDataBaseDAO(source);
        MappingDO mapping = new MappingDO();
        mapping.setVGroup("payments");
        mapping.setNamespace("tenant");
        mapping.setCluster("east");
        assertTrue(dao.insertMappingDO(mapping));
        verify(connection).prepareStatement("INSERT INTO vgroup_table (vgroup,namespace, cluster) VALUES (?, ?, ?)");
    }

    @Test
    void detectionFailureFallsBackToTheUnquotedColumn() throws Exception {
        when(source.getConnection()).thenThrow(new SQLException("not started"));

        VGroupMappingDataBaseDAO dao = new VGroupMappingDataBaseDAO(source);
        MappingDO mapping = new MappingDO();
        mapping.setVGroup("payments");
        mapping.setNamespace("tenant");
        mapping.setCluster("east");
        doReturn(connection).when(source).getConnection();
        assertTrue(dao.insertMappingDO(mapping));
        verify(connection).prepareStatement("INSERT INTO vgroup_table (vgroup,namespace, cluster) VALUES (?, ?, ?)");
    }

    private void mockDatabaseProductName(String productName) throws SQLException {
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn(productName);
    }
}
