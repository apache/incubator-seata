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
package org.apache.seata.spring.annotation.datasource;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.rm.datasource.SeataDataSourceProxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.aop.framework.ProxyFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class SeataAutoDataSourceProxyAdviceTest {

    @AfterEach
    void clearTransactionContext() {
        RootContext.unbindGlobalLockFlag();
        RootContext.unbindBranchType();
        RootContext.unbind();
    }

    @Test
    void usesOriginalDataSourceOutsideGlobalTransaction() throws SQLException {
        assertConnectionSource(false);
    }

    @Test
    void usesSeataProxyForMatchingGlobalTransactionBranch() throws SQLException {
        RootContext.bind("test-xid");
        RootContext.bindBranchType(BranchType.AT);

        assertConnectionSource(true);
    }

    @Test
    void usesOriginalDataSourceForDifferentGlobalTransactionBranch() throws SQLException {
        RootContext.bind("test-xid");
        RootContext.bindBranchType(BranchType.XA);

        assertConnectionSource(false);
    }

    @Test
    void usesSeataProxyForGlobalLockWithoutGlobalTransaction() throws SQLException {
        RootContext.bindGlobalLockFlag();

        assertConnectionSource(true);
    }

    private void assertConnectionSource(boolean useSeataProxy) throws SQLException {
        DataSource original = mock(DataSource.class);
        SeataDataSourceProxy seataProxy = mock(SeataDataSourceProxy.class);
        Connection originalConnection = mock(Connection.class);
        Connection seataConnection = mock(Connection.class);
        when(original.getConnection()).thenReturn(originalConnection);
        when(seataProxy.getConnection()).thenReturn(seataConnection);

        ProxyFactory factory = new ProxyFactory();
        factory.setTarget(original);
        factory.addInterface(DataSource.class);
        factory.addAdvice(createAtAdvice());
        DataSource advisedDataSource = (DataSource) factory.getProxy();

        try (MockedStatic<DataSourceProxyHolder> holder = mockStatic(DataSourceProxyHolder.class)) {
            holder.when(() -> DataSourceProxyHolder.get(original)).thenReturn(seataProxy);

            assertSame(useSeataProxy ? seataConnection : originalConnection, advisedDataSource.getConnection());
        }
    }

    private SeataAutoDataSourceProxyAdvice createAtAdvice() {
        // Avoid changing the JVM-wide default branch type, then use the real context during invocation.
        try (MockedStatic<RootContext> ignored = mockStatic(RootContext.class)) {
            return new SeataAutoDataSourceProxyAdvice(BranchType.AT.name());
        }
    }
}
