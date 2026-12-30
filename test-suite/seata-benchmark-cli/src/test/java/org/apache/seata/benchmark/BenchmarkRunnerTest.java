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
package org.apache.seata.benchmark;

import org.apache.seata.benchmark.model.BenchmarkMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_BEGIN_FAILED;
import static org.apache.seata.benchmark.constant.BenchmarkConstants.STATUS_COMMITTED;
import static org.junit.jupiter.api.Assertions.assertEquals;

class BenchmarkRunnerTest {

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    void everyTransactionStartFailureReturnsOneAndReportsError() {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 10);
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 20);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream previous = System.err;

        try (PrintStream error = new PrintStream(output)) {
            System.setErr(error);
            assertEquals(1, BenchmarkRunner.exitCode(metrics));
        } finally {
            System.setErr(previous);
        }

        assertEquals("Error: Every transaction start failed." + System.lineSeparator(), output.toString());
    }

    @Test
    void aSuccessfulStartWithABeginFailureReturnsZero() {
        BenchmarkMetrics metrics = new BenchmarkMetrics();
        metrics.recordTransaction(STATUS_BEGIN_FAILED, 10);
        metrics.recordTransaction(STATUS_COMMITTED, 20);

        assertEquals(0, BenchmarkRunner.exitCode(metrics));
    }
}
