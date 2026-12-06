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
package org.apache.seata.core.rpc.netty;

import org.apache.seata.common.Constants;
import org.apache.seata.core.model.BranchStatus;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.model.Resource;
import org.apache.seata.core.model.ResourceManager;
import org.apache.seata.core.protocol.ResultCode;
import org.apache.seata.core.protocol.transaction.GlobalBeginRequest;
import org.apache.seata.core.protocol.transaction.GlobalBeginResponse;
import org.apache.seata.core.protocol.transaction.GlobalRollbackRequest;
import org.apache.seata.core.protocol.transaction.GlobalRollbackResponse;
import org.apache.seata.core.rpc.RpcContext;
import org.apache.seata.saga.rm.RMHandlerSaga;
import org.apache.seata.server.coordinator.DefaultCoordinator;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SagaCoordinatorRestartTest extends BaseNettyClientTest {

    @Test
    void restartedCoordinatorReceivesSagaRollbackReply() throws Exception {
        ServerInstance original = startServer(getDynamicPort());
        DefaultCoordinator firstCoordinator =
                (DefaultCoordinator) original.getServer().getHandler();
        firstCoordinator.destroy();

        int port = getDynamicPort();
        configureClient(port);
        ServerInstance restarted = startServer(port);
        DefaultCoordinator coordinator =
                (DefaultCoordinator) restarted.getServer().getHandler();
        String app = "saga-restart";
        String group = "default_tx_group";
        RmNettyRemotingClient rm = RmNettyRemotingClient.getInstance(app, group);
        try {
            assertNotSame(firstCoordinator, coordinator);
            String resourceId = app + "#" + group;
            ResourceManager resources = mock(ResourceManager.class);
            when(resources.getManagedResources())
                    .thenReturn(Collections.singletonMap(resourceId, mock(Resource.class)));
            rm.setResourceManager(resources);
            rm.setTransactionMessageHandler(new RMHandlerSaga() {
                @Override
                protected ResourceManager getResourceManager() {
                    return resources;
                }
            });
            rm.init();
            rm.getClientChannelManager().acquireChannel(restarted.getAddress());

            RpcContext context = new RpcContext();
            context.setApplicationId(app);
            context.setTransactionServiceGroup(group);
            GlobalBeginRequest begin = new GlobalBeginRequest();
            begin.setTransactionName(Constants.SAGA_TRANS_NAME_PREFIX + "restart");
            begin.setTimeout(60000);
            GlobalBeginResponse started = coordinator.handle(begin, context);
            assertEquals(ResultCode.Success, started.getResultCode());

            String xid = started.getXid();
            when(resources.branchRollback(eq(BranchType.SAGA), eq(xid), anyLong(), eq(resourceId), anyString()))
                    .thenReturn(BranchStatus.PhaseTwo_Rollbacked);
            GlobalRollbackRequest rollback = new GlobalRollbackRequest();
            rollback.setXid(xid);
            GlobalRollbackResponse rolledBack = coordinator.handle(rollback, context);

            verify(resources).branchRollback(eq(BranchType.SAGA), eq(xid), anyLong(), eq(resourceId), anyString());
            assertEquals(ResultCode.Success, rolledBack.getResultCode(), rolledBack.getMsg());
            assertEquals(GlobalStatus.Rollbacked, rolledBack.getGlobalStatus());
        } finally {
            try {
                rm.destroy();
            } finally {
                coordinator.destroy();
            }
        }
    }
}
