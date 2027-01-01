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
package org.apache.seata.benchmark.config;

import org.apache.seata.core.model.BranchType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BenchmarkConfigTest {

    private BenchmarkConfig saga(int branches) {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.SAGA);
        config.setThreads(1);
        config.setBranches(branches);
        return config;
    }

    @Test
    void rejectsFailureAtAbsentStepInExplicitSimpleSaga() {
        BenchmarkConfig config = saga(3);
        config.setSagaShape(" SIMPLE ");
        config.setSagaFailStep("payment");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(error.getMessage().contains("--saga-fail-step"));
    }

    @Test
    void rejectsTimeoutAtAbsentStepInDefaultSimpleSaga() {
        BenchmarkConfig config = saga(2);
        config.setSagaTimeoutStep("inventory");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(error.getMessage().contains("--saga-timeout-step"));
    }

    @Test
    void rejectsStepInjectionWithoutAStateMachine() {
        BenchmarkConfig config = saga(0);
        config.setSagaShape("order");
        config.setSagaFailStep("order");

        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    void acceptsOrderStepInSimpleSaga() {
        BenchmarkConfig config = saga(1);
        config.setSagaFailStep(" ORDER ");
        config.setSagaTimeoutStep("order");
        assertDoesNotThrow(config::validate);
    }

    @Test
    void acceptsAllStepsWithExplicitOrInferredOrderShape() {
        BenchmarkConfig config = saga(3);
        config.setSagaFailStep("inventory");
        config.setSagaTimeoutStep("payment");
        assertDoesNotThrow(config::validate);

        config.setBranches(1);
        config.setSagaShape("order");
        assertDoesNotThrow(config::validate);
    }

    @Test
    void skipsSagaTargetChecksForOtherModes() {
        BenchmarkConfig config = new BenchmarkConfig();
        config.setMode(BranchType.AT);
        config.setThreads(1);
        config.setBranches(0);
        config.setSagaFailStep("payment");
        config.setSagaTimeoutStep("inventory");

        assertDoesNotThrow(config::validate);
    }

    @Test
    void acceptsEmptyModeWithoutStepInjection() {
        assertDoesNotThrow(saga(0)::validate);
    }
}
