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
package org.apache.seata.serializer.seata.protocol.transaction;

import org.apache.seata.core.model.BranchStatus;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.protocol.ProtocolConstants;
import org.apache.seata.core.protocol.transaction.BranchReportRequest;
import org.apache.seata.serializer.seata.SeataSerializer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The type Branch report request codec test.
 *
 */
public class BranchReportRequestSerializerTest {

    /**
     * The Seata codec.
     */
    SeataSerializer seataSerializer = new SeataSerializer(ProtocolConstants.VERSION);

    /**
     * Test codec.
     */
    @Test
    public void roundTripsAbsentOptionalFields() {
        BranchReportRequest request = new BranchReportRequest();
        request.setBranchType(BranchType.AT);
        request.setStatus(BranchStatus.PhaseOne_Done);

        BranchReportRequest decoded = seataSerializer.deserialize(seataSerializer.serialize(request));

        assertThat(decoded.getBranchType()).isEqualTo(BranchType.AT);
        assertThat(decoded.getXid()).isNull();
        assertThat(decoded.getResourceId()).isNull();
        assertThat(decoded.getApplicationData()).isNull();
    }

    @Test
    public void test_codec() {
        BranchReportRequest branchReportRequest = new BranchReportRequest();
        branchReportRequest.setBranchId(1346);
        branchReportRequest.setBranchType(BranchType.TCC);
        branchReportRequest.setApplicationData("acds");
        branchReportRequest.setResourceId("aaa");
        branchReportRequest.setStatus(BranchStatus.PhaseOne_Done);
        branchReportRequest.setXid("abc123");

        byte[] bytes = seataSerializer.serialize(branchReportRequest);

        BranchReportRequest branchReportRequest2 = seataSerializer.deserialize(bytes);
        assertThat(branchReportRequest2.getBranchId()).isEqualTo(branchReportRequest.getBranchId());
        assertThat(branchReportRequest2.getBranchType()).isEqualTo(branchReportRequest.getBranchType());
        assertThat(branchReportRequest2.getApplicationData()).isEqualTo(branchReportRequest.getApplicationData());
        assertThat(branchReportRequest2.getResourceId()).isEqualTo(branchReportRequest.getResourceId());
        assertThat(branchReportRequest2.getStatus()).isEqualTo(branchReportRequest.getStatus());
        assertThat(branchReportRequest2.getXid()).isEqualTo(branchReportRequest.getXid());
    }
}
