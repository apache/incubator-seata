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
package org.apache.seata.saga.engine.annotation;

import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaMethodControlFlowTest {
    private final AnnotationConfigApplicationContext context =
            new AnnotationConfigApplicationContext(SagaMethodTest.Beans.class, Workflow.class, Steps.class);
    private final Steps steps = context.getBean(Steps.class);
    private final Workflow flow = context.getBean(Workflow.class);

    @AfterEach
    void close() {
        context.close();
    }

    @Test
    void nestedBranchesShortCircuitAndRunTheCommonTailExactlyAsJavaDoes() {
        assertTrue(steps.calls.isEmpty());
        for (int mask = 0; mask < 8; mask++) {
            String request = Integer.toBinaryString(mask);
            Steps direct = new Steps();
            new Workflow(direct).choose(request);
            flow.choose(request);
            assertEquals(direct.calls, steps.calls, request);
            steps.calls.clear();
        }
    }

    @Test
    void counterLoopsRespectBreakAndContinueAtDifferentIterations() {
        for (String request : Arrays.asList("1", "01", "001", "000")) {
            Steps direct = new Steps();
            new Workflow(direct).counted(request);
            flow.counted(request);
            assertEquals(direct.calls, steps.calls, request);
            steps.calls.clear();
            steps.index = 0;
        }
    }

    @Test
    void eachIterationCompensatesItsOwnLogRecordExactlyOnceInReverseOrder() {
        StateMachineInstance result = assertThrows(SagaExecutionException.class, () -> flow.cancel("A"))
                .getInstance();
        assertEquals(ExecutionStatus.SU, result.getCompensationStatus());
        assertEquals(Arrays.asList("hold", "hold", "hold", "release", "release", "release"), steps.calls);
        List<StateInstance> log = result.getStateList();
        assertEquals(6, log.size());
        assertNotEquals(log.get(0).getName(), log.get(1).getName());
        assertNotEquals(log.get(1).getName(), log.get(2).getName());
        for (int i = 0; i < 3; i++) {
            assertEquals(log.get(i).getId(), log.get(5 - i).getStateIdCompensatedFor());
        }
    }

    @Test
    void whileAndDoWhileCanTerminateFromTheCondition() {
        flow.before("10");
        assertEquals(Arrays.asList("test", "hold", "test", "finish"), steps.calls);
        steps.calls.clear();
        steps.index = 0;
        flow.after("10");
        assertEquals(Arrays.asList("hold", "test", "hold", "test"), steps.calls);
    }

    @Test
    void aShortCircuitLoopExitAndABareReturnInTheBodyHaveDifferentOutcomes() {
        flow.compound("110");
        assertEquals(Arrays.asList("hold", "test", "test", "hold", "test"), steps.calls);
        steps.calls.clear();
        steps.index = 0;
        StateMachineInstance guarded = assertThrows(SagaExecutionException.class, () -> flow.guarded("10"))
                .getInstance();
        assertEquals(ExecutionStatus.UN, guarded.getStatus());
        assertEquals(Arrays.asList("test", "test"), steps.calls);
    }

    @Test
    void finalCounterComparisonCanExitAtTheLimitWithoutAllowingAnExtraIteration() {
        flow.exactlyThree("A");
        assertEquals(Arrays.asList("hold", "hold", "hold", "finish"), steps.calls);
        steps.calls.clear();
        StateMachineInstance result = assertThrows(SagaExecutionException.class, () -> flow.fourRequested("B"))
                .getInstance();
        assertEquals(Arrays.asList("hold", "hold", "hold"), steps.calls);
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
    }

    @Test
    void aSecondLocalComparisonCanExitAtTheLimit() {
        flow.twoCounters("A");
        assertEquals(Arrays.asList("hold", "hold", "hold", "finish"), steps.calls);
    }

    @Test
    void aSecondServiceConditionCannotBeProbedAtTheLimit() {
        StateMachineInstance result = assertThrows(SagaExecutionException.class, () -> flow.mixedCondition("110"))
                .getInstance();
        assertEquals(Arrays.asList("test", "hold", "test", "hold"), steps.calls);
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
    }

    @Test
    void aSecondCounterTestWithASideEffectCannotProveAnExit() {
        StateMachineInstance result = assertThrows(SagaExecutionException.class, () -> flow.mutatingCondition("A"))
                .getInstance();
        assertEquals(Arrays.asList("hold", "hold"), steps.calls);
        assertEquals(ExecutionStatus.UN, result.getStatus());
    }

    @Test
    void exceedingTheDeclaredBoundCannotRepeatTheGuardOrFallThroughToSuccess() {
        StateMachineInstance result = assertThrows(SagaExecutionException.class, () -> flow.before("110"))
                .getInstance();
        assertEquals(Arrays.asList("test", "hold", "test", "hold"), steps.calls);
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
    }

    static class Steps {
        final List<String> calls = new ArrayList<>();
        int index;

        @SagaStep
        public boolean first(String bits) {
            calls.add("first");
            return bits.endsWith("1");
        }

        @SagaStep
        public boolean second(String bits) {
            calls.add("second");
            return (Integer.parseInt(bits, 2) & 2) != 0;
        }

        @SagaStep
        public boolean blocked(String bits) {
            calls.add("blocked");
            return (Integer.parseInt(bits, 2) & 4) != 0;
        }

        @SagaStep
        public boolean next(String bits) {
            calls.add("test");
            return bits.charAt(index++) == '1';
        }

        @SagaStep(compensate = "release")
        public void hold(String id) {
            calls.add("hold");
        }

        public void release(String id) {
            calls.add("release");
        }

        @SagaStep
        public void skip(String id) {
            calls.add("skip");
        }

        @SagaStep
        public void finish(String id) {
            calls.add("finish");
        }
    }

    static class Workflow {
        private final Steps steps;

        Workflow(Steps steps) {
            this.steps = steps;
        }

        @Saga(name = "choose", version = "1")
        public void choose(String id) {
            if ((steps.first(id) || steps.second(id)) && !steps.blocked(id)) {
                if (steps.second(id)) {
                    steps.hold(id);
                }
            } else {
                steps.skip(id);
            }
            steps.finish(id);
        }

        @Saga(name = "counted", version = "1")
        public void counted(String id) {
            for (int i = 0; i < 4; i++) {
                if (i == 1) {
                    continue;
                }
                if (steps.next(id)) {
                    break;
                }
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "cancel", version = "1")
        public void cancel(String id) {
            for (int i = 3; i > 0; i--) {
                steps.hold(id);
            }
            SagaFlow.rollback();
        }

        @Saga(name = "exactlyThree", version = "1", maxIterations = 3)
        public void exactlyThree(String id) {
            for (int i = 0; i < 3; i++) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "twoCounters", version = "1", maxIterations = 3)
        public void twoCounters(String id) {
            for (int i = 0, remaining = 3; i < 4 && remaining > 0; i++, remaining--) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "mixedCondition", version = "1", maxIterations = 2)
        public void mixedCondition(String id) {
            for (int i = 0; i < 3 && steps.next(id); i++) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "mutatingCondition", version = "1", maxIterations = 2)
        public void mutatingCondition(String id) {
            for (int i = 0, remaining = 2; i < 3 && remaining-- > 0; i++) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "fourRequested", version = "1", maxIterations = 3)
        public void fourRequested(String id) {
            for (int i = 0; i < 4; i++) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "before", version = "1", maxIterations = 2)
        public void before(String id) {
            while (steps.next(id)) {
                steps.hold(id);
            }
            steps.finish(id);
        }

        @Saga(name = "compound", version = "1", maxIterations = 2)
        public void compound(String id) {
            do {
                steps.hold(id);
            } while (steps.next(id) && steps.next(id));
        }

        @Saga(name = "guarded", version = "1", maxIterations = 2)
        public void guarded(String id) {
            while (steps.next(id)) {
                if (!steps.next(id)) {
                    return;
                }
                steps.hold(id);
            }
        }

        @Saga(name = "after", version = "1", maxIterations = 2)
        public void after(String id) {
            do {
                steps.hold(id);
            } while (steps.next(id));
        }
    }
}
