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
package org.apache.seata.server.coordinator;

import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.protocol.transaction.BranchCommitRequest;
import org.apache.seata.core.protocol.transaction.BranchCommitResponse;
import org.apache.seata.core.protocol.transaction.BranchRollbackRequest;
import org.apache.seata.core.protocol.transaction.BranchRollbackResponse;
import org.apache.seata.core.rpc.RemotingServer;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.session.BranchSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for the tryOtherApp flag passed when the server sends two phase branch requests.
 */
public class CoreTryOtherAppTest extends BaseSpringBootTest {

    private static final String RESOURCE_ID = "tb_test";

    private static final String CLIENT_ID = "test_client";

    private RemotingServer remotingServer;

    private TestableCore core;

    @BeforeEach
    public void setUp() throws Exception {
        remotingServer = mock(RemotingServer.class);
        core = new TestableCore(remotingServer);
    }

    @Test
    public void atBranchTriesOtherAppByDefault() throws Exception {
        when(remotingServer.sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(), eq(true)))
                .thenReturn(new BranchCommitResponse());

        core.doBranchCommitSend(branchSession(BranchType.AT));

        verify(remotingServer)
                .sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(BranchCommitRequest.class), eq(true));
    }

    @Test
    public void nonAtBranchDoesNotTryOtherAppByDefault() throws Exception {
        when(remotingServer.sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(), eq(false)))
                .thenReturn(new BranchCommitResponse());

        core.doBranchCommitSend(branchSession(BranchType.TCC));

        verify(remotingServer)
                .sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(BranchCommitRequest.class), eq(false));
    }

    @Test
    public void nonAtBranchTriesOtherAppWhenEnabled() throws Exception {
        ReflectionTestUtils.setField(core, "tryOtherAppForBranch", true);
        when(remotingServer.sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(), eq(true)))
                .thenReturn(new BranchRollbackResponse());

        core.doBranchRollbackSend(branchSession(BranchType.TCC));

        verify(remotingServer)
                .sendSyncRequest(eq(RESOURCE_ID), eq(CLIENT_ID), any(BranchRollbackRequest.class), eq(true));
    }

    private static BranchSession branchSession(BranchType branchType) {
        BranchSession branchSession = new BranchSession();
        branchSession.setBranchType(branchType);
        branchSession.setResourceId(RESOURCE_ID);
        branchSession.setClientId(CLIENT_ID);
        return branchSession;
    }

    private static class TestableCore extends AbstractCore {

        TestableCore(RemotingServer remotingServer) {
            super(remotingServer);
        }

        @Override
        public BranchType getHandleBranchType() {
            return BranchType.TCC;
        }

        void doBranchCommitSend(BranchSession branchSession) throws Exception {
            branchCommitSend(new BranchCommitRequest(), null, branchSession);
        }

        void doBranchRollbackSend(BranchSession branchSession) throws Exception {
            branchRollbackSend(new BranchRollbackRequest(), null, branchSession);
        }
    }
}
