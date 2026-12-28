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
package org.apache.seata.benchmark.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_BEGIN_FAILED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMMITTED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_FAILED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_ROLLBACKED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BenchmarkMetricsTest {

    @Test
    void recognizesAllBeginFailuresAndKeepsThemInExecutionFailureTotals() {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 10);
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 20);

        assertTrue(metrics.allTransactionStartsFailed());
        assertEquals(2, metrics.getExecutionFailedCount());
        assertEquals(0, metrics.getUnknownCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {STATUS_COMMITTED, STATUS_ROLLBACKED, STATUS_FAILED})
    void reportsMixedOutcomesAsNonfatal(String otherStatus) {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 10);
        metrics.recordTransaction(otherStatus, 20);

        assertFalse(metrics.allTransactionStartsFailed());
    }

    @Test
    void measuresBeginFailuresAfterWarmupReset() {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        assertFalse(metrics.allTransactionStartsFailed());
        metrics.recordTransaction(STATUS_COMMITTED, 10);
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 20);

        metrics.reset();

        assertFalse(metrics.allTransactionStartsFailed());
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 30);
        assertTrue(metrics.allTransactionStartsFailed());
    }
}
