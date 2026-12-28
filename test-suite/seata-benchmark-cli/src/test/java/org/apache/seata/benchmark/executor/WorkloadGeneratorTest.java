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
import org.apache.seata.benchmark.model.BenchmarkMetrics;
import org.apache.seata.benchmark.model.TransactionRecord;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_BEGIN_FAILED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMMITTED;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkloadGeneratorTest {

    @Test
    void doesNotStartAnotherTransactionWhenTheRateLimitWaitReachesTheDeadline() throws InterruptedException {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setThreads(3);
        config.setTargetTps(1);
        config.setDuration(1);
        config.setWarmupDuration(0);

        BenchmarkMetrics metrics = new BenchmarkMetrics();
        CountDownLatch firstAttempt = new CountDownLatch(1);
        AtomicLong firstStart = new AtomicLong();
        TransactionExecutor executor = new TransactionExecutor() {
            @Override
            public TransactionRecord execute() {
                long now = System.currentTimeMillis();
                long firstStartMillis = firstStart.updateAndGet(previous -> previous == 0 ? now : previous);
                firstAttempt.countDown();
                // A start more than one full window after the first attempt is necessarily late.
                if (now - firstStartMillis <= TimeUnit.SECONDS.toMillis(config.getDuration())) {
                    return new TransactionRecord(null, STATUS_BEGIN_FAILED, 0, 0, false);
                }
                return new TransactionRecord("xid", STATUS_COMMITTED, 0, 0, true);
            }

            @Override
            public void init() {}

            @Override
            public void destroy() {}
        };

        WorkloadGenerator generator = new WorkloadGenerator(config, executor, metrics);
        try {
            generator.start();
            assertTrue(firstAttempt.await(5, TimeUnit.SECONDS));
            generator.waitForCompletion();

            assertTrue(metrics.allTransactionStartsFailed());
        } finally {
            generator.stop();
        }
    }
}
