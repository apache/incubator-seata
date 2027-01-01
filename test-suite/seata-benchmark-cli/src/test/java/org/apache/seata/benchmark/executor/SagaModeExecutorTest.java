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
package org.apache.seata.benchmark.executor;

import org.apache.seata.benchmark.config.BenchmarkConfig;
import org.apache.seata.core.model.BranchType;
import org.junit.jupiter.api.Test;

import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMMITTED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMPENSATED;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SagaModeExecutorTest {

    @Test
    void explicitOrderShapeReachesPaymentEvenWithOneBranch() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setBranches(1);
        config.setSagaShape("order");
        config.setSagaFailStep("payment");
        config.setRollbackPercentage(100);

        assertEquals(STATUS_COMPENSATED, execute(config));
    }

    @Test
    void simpleSagaCommitsWithoutFaultInjection() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setBranches(1);
        config.setRollbackPercentage(0);

        assertEquals(STATUS_COMMITTED, execute(config));
    }

    private String execute(BenchmarkConfig config) {
        config.setMode(BranchType.SAGA);
        config.setThreads(1);
        config.validate();

        SagaModeExecutor executor = new SagaModeExecutor(config);
        try {
            executor.init();
            return executor.execute().getStatus();
        } finally {
            executor.destroy();
        }
    }
}
