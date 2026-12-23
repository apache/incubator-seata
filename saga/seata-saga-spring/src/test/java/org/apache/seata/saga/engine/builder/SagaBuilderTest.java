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
package org.apache.seata.saga.engine.builder;

import org.apache.seata.saga.engine.impl.DefaultStateMachineConfig;
import org.apache.seata.saga.engine.impl.ProcessCtrlStateMachineEngine;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.apache.seata.saga.statelang.domain.impl.StateMachineImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaBuilderTest {
    private final DefaultStateMachineConfig config = new DefaultStateMachineConfig();
    private SagaFactory factory;

    @BeforeEach
    void initialize() throws Exception {
        config.setResources(new String[0]);
        config.setEnableAsync(false);
        config.afterPropertiesSet();
        ProcessCtrlStateMachineEngine engine = new ProcessCtrlStateMachineEngine();
        engine.setStateMachineConfig(config);
        factory = new SagaFactory(engine);
    }

    @Test
    void invalidGraphFailsBeforeRegistration() {
        assertThrows(IllegalArgumentException.class, () -> factory.create("checkout", int.class));
        SagaBuilder<String> builder = factory.create("checkout", String.class);
        assertThrows(IllegalStateException.class, () -> builder.actionVoid(id -> {}));
        assertThrows(IllegalStateException.class, builder::build);
        builder.version("1");
        assertThrows(IllegalStateException.class, builder::build);
        builder.step("pay");
        assertThrows(IllegalStateException.class, builder::build);
        assertThrows(IllegalArgumentException.class, () -> builder.step("pay"));
        assertThrows(IllegalArgumentException.class, () -> builder.step("~rollback"));
        assertThrows(IllegalArgumentException.class, () -> builder.retry(Exception.class, -1));
        assertThrows(IllegalArgumentException.class, () -> builder.retry(Exception.class, 1, Duration.ofSeconds(-1)));
        assertThrows(NullPointerException.class, () -> builder.actionWithOutcome(id -> true, null));
        assertThrows(NullPointerException.class, () -> builder.actionWithOutcome(null, value -> Outcome.UNKNOWN));
        builder.actionVoid(id -> {});
        assertThrows(IllegalStateException.class, () -> builder.actionVoid(id -> {}));
        assertThrows(IllegalStateException.class, () -> builder.action(id -> true, Boolean.TRUE::equals));
        assertThrows(
                IllegalStateException.class, () -> builder.actionWithOutcome(id -> true, value -> Outcome.SUCCEEDED));
        builder.compensate(id -> true, Boolean.TRUE::equals);
        assertThrows(IllegalStateException.class, () -> builder.compensateVoid(id -> {}));
        assertEquals(ExecutionStatus.SU, builder.build().execute("A").getStatus());
    }

    @Test
    void persistedNamesReserveSpaceForTheVersionAndCompensationPrefix() {
        assertThrows(IllegalArgumentException.class, () -> factory.create("checkout@1", String.class));
        String name = String.join("", Collections.nCopies(121, "x"));
        SagaBuilder<String> builder = factory.create(name, String.class).version("10");
        assertThrows(IllegalArgumentException.class, () -> builder.step(" "));
        assertThrows(IllegalArgumentException.class, () -> builder.step("pay-loop-1"));
        assertThrows(IllegalArgumentException.class, () -> builder.step(name + "ab"));
        builder.step(name + "a").actionVoid(id -> {}).compensateVoid(id -> {});
        assertThrows(IllegalArgumentException.class, builder::build);
        StateMachineInstance order = builder.version("1").build().execute("A");
        assertEquals(128, order.getStateMachine().getName().length());
        assertEquals(ExecutionStatus.SU, order.getStatus());
    }

    @Test
    void invalidTargetsAndDuplicatePoliciesCannotOverwriteAConfiguredStep() {
        SagaBuilder<String> builder = factory.create("checkout", String.class)
                .version("1")
                .step("reserve")
                .actionVoid(id -> {})
                .step("confirm");
        assertThrows(IllegalArgumentException.class, () -> builder.next(" "));
        assertThrows(IllegalArgumentException.class, () -> builder.next("reserve"));
        assertThrows(IllegalArgumentException.class, () -> builder.next("~undo~reserve"));
        builder.next(SagaBuilder.SUCCESS);
        assertThrows(IllegalStateException.class, () -> builder.next(SagaBuilder.ROLLBACK));
        assertThrows(IllegalStateException.class, () -> builder.branch(id -> false, "ship", SagaBuilder.ROLLBACK));
        assertThrows(IllegalStateException.class, () -> builder.payment(id -> false, "ship", SagaBuilder.ROLLBACK));
        builder.actionVoid(id -> {}).retry(SocketTimeoutException.class, 1).rollbackOn(IllegalArgumentException.class);
        assertThrows(IllegalStateException.class, () -> builder.retry(Exception.class, 2));
        assertThrows(IllegalStateException.class, () -> builder.rollbackOn(Exception.class));
        assertEquals(ExecutionStatus.SU, builder.build().execute("A").getStatus());
    }

    @Test
    void aPaymentTimeoutRequiresReconciliationEvenWithAnExplicitDeclineRoute() {
        List<String> calls = new ArrayList<>();
        Supplier<SagaBuilder<String>> checkout = () -> factory.create("checkout", String.class)
                .version("1")
                .step("reserve")
                .actionVoid(id -> calls.add("reserve"))
                .compensateVoid(id -> calls.add("release"))
                .step("pay")
                .payment(
                        id -> {
                            calls.add("pay/" + id);
                            throw new SocketTimeoutException("missing response");
                        },
                        SagaBuilder.SUCCESS,
                        SagaBuilder.ROLLBACK);
        assertThrows(
                IllegalStateException.class,
                () -> checkout.get().retry(SocketTimeoutException.class, 1).build());
        assertThrows(
                IllegalStateException.class,
                () -> checkout.get().rollbackOn(SocketTimeoutException.class).build());
        StateMachineInstance pending = checkout.get().build().execute("A");
        assertEquals(ExecutionStatus.UN, pending.getStatus());
        assertNull(pending.getCompensationStatus());
        assertEquals(Arrays.asList("reserve", "pay/A"), calls);
    }

    @Test
    void voidStepsHaveNoOutputAndReturningStepsKeepTheOriginalObject() {
        Object receipt = new Object();
        StateMachineInstance instance = factory.create("order", String.class)
                .version("1")
                .step("reserve")
                .actionVoid(id -> {})
                .rollbackOn(IllegalArgumentException.class)
                .step("pay")
                .action(id -> receipt, result -> result == receipt)
                .rollbackOn(IllegalArgumentException.class)
                .build()
                .execute("A");
        assertEquals(ExecutionStatus.SU, instance.getStatus());
        assertNull(instance.getStateList().get(0).getOutputParams());
        assertSame(receipt, instance.getStateList().get(1).getOutputParams());
    }

    @Test
    void unconfirmedPaymentRetainsFalseAndNeverCreatesAnOrderOrRefunds() {
        List<String> calls = new ArrayList<>();
        StateMachineInstance instance = factory.create("order", String.class)
                .version("1")
                .step("pay")
                .action(
                        id -> {
                            calls.add("pay");
                            return false;
                        },
                        Boolean.TRUE::equals)
                .retry(Exception.class, 2)
                .rollbackOn(Exception.class)
                .compensateVoid(id -> calls.add("refund"))
                .step("create")
                .actionVoid(id -> calls.add("create"))
                .build()
                .execute("A");
        assertEquals(Arrays.asList("pay"), calls);
        assertEquals(ExecutionStatus.UN, instance.getStatus());
        assertNull(instance.getCompensationStatus());
        assertEquals(Boolean.FALSE, instance.getStateList().get(0).getOutputParams());
        assertEquals(ExecutionStatus.UN, instance.getStateList().get(0).getStatus());
    }

    @Test
    void callerCanExplicitlyAcceptFalseOrNull() {
        StateMachineInstance instance = factory.create("check", String.class)
                .version("1")
                .step("isBlocked")
                .action(id -> false, blocked -> !blocked)
                .step("findDuplicate")
                .action(id -> null, result -> result == null)
                .build()
                .execute("A");
        assertEquals(ExecutionStatus.SU, instance.getStatus());
        assertEquals(Boolean.FALSE, instance.getStateList().get(0).getOutputParams());
        assertNull(instance.getStateList().get(1).getOutputParams());
    }

    @Test
    void nullResultIsCheckedEvenThoughVoidActionsAlsoHaveNoOutput() {
        AtomicInteger checks = new AtomicInteger();
        StateMachineInstance instance = factory.create("payment", String.class)
                .version("1")
                .step("pay")
                .action(id -> (Boolean) null, paid -> {
                    checks.incrementAndGet();
                    return Boolean.TRUE.equals(paid);
                })
                .step("create")
                .actionVoid(id -> {
                    throw new AssertionError("Missing confirmation");
                })
                .build()
                .execute("A");
        assertEquals(1, checks.get());
        assertEquals(1, instance.getStateList().size());
        assertEquals(ExecutionStatus.UN, instance.getStatus());
        assertNull(instance.getStateList().get(0).getOutputParams());
    }

    @Test
    void matcherErrorsDoNotRepeatPaymentOrTriggerTheActionsRollbackRule() {
        AtomicInteger calls = new AtomicInteger();
        IllegalArgumentException invalidResult = new IllegalArgumentException("Unexpected status code");
        StateMachineInstance failed = factory.create("checkout", String.class)
                .version("1")
                .step("pay")
                .action(id -> calls.incrementAndGet(), code -> {
                    throw invalidResult;
                })
                .retry(IllegalArgumentException.class, 1)
                .rollbackOn(IllegalArgumentException.class)
                .compensateVoid(id -> calls.incrementAndGet())
                .step("create")
                .actionVoid(id -> calls.incrementAndGet())
                .build()
                .execute("A");
        assertEquals(1, calls.get());
        assertEquals(ExecutionStatus.UN, failed.getStatus());
        assertNull(failed.getCompensationStatus());
        assertSame(invalidResult, failed.getException());
        assertEquals(1, failed.getStateList().get(0).getOutputParams());
    }

    @Test
    void everyDeclinePathMustResolveBeforeSuccess() {
        assertThrows(IllegalArgumentException.class, () -> factory.create("unsettled", String.class)
                .version("1")
                .step("charge")
                .payment(id -> false, SagaBuilder.SUCCESS, "decision")
                .step("decision")
                .branch(id -> true, SagaBuilder.ROLLBACK, "audit")
                .step("audit")
                .actionVoid(id -> {})
                .build());
        Saga<String> alternative = factory.create("alternate", String.class)
                .version("1")
                .step("charge")
                .payment(id -> false, SagaBuilder.SUCCESS, "second")
                .step("second")
                .payment("paid"::equals, SagaBuilder.SUCCESS, SagaBuilder.ROLLBACK)
                .build();
        assertEquals(ExecutionStatus.SU, alternative.execute("paid").getStatus());
        assertNotEquals(ExecutionStatus.SU, alternative.execute("declined").getStatus());
    }

    @Test
    void branchOnlyCompensatesConfirmedUpdatesInReverseOrder() {
        List<String> calls = new ArrayList<>();
        Saga<String> flow = factory.create("checkout", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> calls.add("stock"))
                .compensateVoid(id -> calls.add("restore"))
                .step("pay")
                .branch(
                        id -> {
                            calls.add("pay");
                            return "paid".equals(id);
                        },
                        "create",
                        SagaBuilder.ROLLBACK)
                .compensateVoid(id -> calls.add("refund"))
                .step("create")
                .branch(
                        id -> {
                            calls.add("create");
                            return false;
                        },
                        SagaBuilder.SUCCESS,
                        SagaBuilder.ROLLBACK)
                .build();
        StateMachineInstance declined = flow.execute("declined");
        assertEquals(ExecutionStatus.SU, declined.getCompensationStatus());
        assertEquals(Arrays.asList("stock", "pay", "restore"), calls);
        calls.clear();
        StateMachineInstance cancelled = flow.execute("paid");
        assertEquals(ExecutionStatus.SU, cancelled.getCompensationStatus());
        assertEquals(Arrays.asList("stock", "pay", "create", "refund", "restore"), calls);
    }

    @Test
    void missingOrExceptionalBranchResultCannotSelectEitherArm() {
        List<String> calls = new ArrayList<>();
        Saga<String> flow = factory.create("checkout", String.class)
                .version("1")
                .step("pay")
                .branch(
                        id -> {
                            if ("error".equals(id)) {
                                throw new IllegalStateException("payment status unavailable");
                            }
                            return null;
                        },
                        "create",
                        "notify")
                .step("create")
                .actionVoid(calls::add)
                .next(SagaBuilder.SUCCESS)
                .step("notify")
                .actionVoid(calls::add)
                .build();
        for (String id : Arrays.asList("missing", "error")) {
            StateMachineInstance result = flow.execute(id);
            assertNotEquals(ExecutionStatus.SU, result.getStatus());
            assertNull(result.getCompensationStatus());
            assertTrue(calls.isEmpty());
        }
    }

    @Test
    void aRejectionOnTheFirstStepEndsWithoutCallingItsOwnCompensation() {
        AtomicInteger checks = new AtomicInteger();
        List<String> calls = new ArrayList<>();
        StateMachineInstance rejected = factory.create("checkout", String.class)
                .version("1")
                .step("pay")
                .actionWithOutcome(
                        id -> {
                            calls.add("pay");
                            return false;
                        },
                        paid -> checks.incrementAndGet() == 1 ? Outcome.REJECTED_AND_COMPENSATE : Outcome.SUCCEEDED)
                .compensateVoid(id -> calls.add("refund"))
                .step("create")
                .actionVoid(id -> calls.add("create"))
                .build()
                .execute("A");
        assertEquals(1, checks.get());
        assertEquals(Arrays.asList("pay"), calls);
        assertEquals(ExecutionStatus.FA, rejected.getStateList().get(0).getStatus());
        assertEquals(ExecutionStatus.FA, rejected.getStatus());
        assertNull(rejected.getCompensationStatus());
    }

    @Test
    void aMissingDecisionIsUnknownButANullOutputCanBeClassified() {
        AtomicInteger checks = new AtomicInteger();
        StateMachineInstance result = factory.create("lookup", String.class)
                .version("1")
                .step("findDuplicate")
                .actionWithOutcome(id -> null, duplicate -> {
                    checks.incrementAndGet();
                    return duplicate == null ? Outcome.SUCCEEDED : Outcome.UNKNOWN;
                })
                .step("pay")
                .actionWithOutcome(id -> false, paid -> null)
                .step("create")
                .actionVoid(id -> {
                    throw new AssertionError("Missing decision");
                })
                .build()
                .execute("A");
        assertEquals(1, checks.get());
        assertEquals(2, result.getStateList().size());
        assertEquals(ExecutionStatus.SU, result.getStateList().get(0).getStatus());
        assertEquals(ExecutionStatus.UN, result.getStateList().get(1).getStatus());
        assertEquals(Boolean.FALSE, result.getStateList().get(1).getOutputParams());
        assertEquals(ExecutionStatus.UN, result.getStatus());
        assertNull(result.getCompensationStatus());
    }

    @Test
    void classifierFailureDoesNotMatchRetryOrRollbackEvenWithStockReserved() {
        IllegalArgumentException invalid = new IllegalArgumentException("Invalid payment status");
        List<String> calls = new ArrayList<>();
        Object receipt = new Object();
        StateMachineInstance result = factory.create("checkout", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> calls.add("stock"))
                .compensateVoid(id -> calls.add("restore"))
                .step("pay")
                .actionWithOutcome(
                        id -> {
                            calls.add("pay");
                            return receipt;
                        },
                        output -> {
                            assertSame(receipt, output);
                            throw invalid;
                        })
                .retry(IllegalArgumentException.class, 2)
                .rollbackOn(IllegalArgumentException.class)
                .compensateVoid(id -> calls.add("refund"))
                .step("create")
                .actionVoid(id -> calls.add("create"))
                .build()
                .execute("A");
        assertEquals(Arrays.asList("stock", "pay"), calls);
        assertSame(receipt, result.getStateList().get(1).getOutputParams());
        assertSame(invalid, result.getException());
        assertEquals(ExecutionStatus.UN, result.getStateList().get(1).getStatus());
        assertNull(result.getCompensationStatus());
    }

    @Test
    void concurrentOrdersUseTheirOwnDecisionForStatusAndRouting() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        AtomicInteger checks = new AtomicInteger();
        List<String> calls = new CopyOnWriteArrayList<>();
        Saga<String> saga = factory.create("checkout", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> {})
                .compensateVoid(id -> calls.add("restore/" + id))
                .step("pay")
                .actionWithOutcome(
                        id -> {
                            started.countDown();
                            if (!started.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Second order did not start");
                            }
                            return id;
                        },
                        id -> {
                            checks.incrementAndGet();
                            return "A".equals(id) ? Outcome.REJECTED_AND_COMPENSATE : Outcome.SUCCEEDED;
                        })
                .compensateVoid(id -> calls.add("refund/" + id))
                .step("create")
                .actionVoid(id -> calls.add("create/" + id))
                .build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<StateMachineInstance> a = pool.submit(() -> saga.execute("A"));
            Future<StateMachineInstance> b = pool.submit(() -> saga.execute("B"));
            StateMachineInstance rejected = a.get(10, TimeUnit.SECONDS);
            StateMachineInstance accepted = b.get(10, TimeUnit.SECONDS);
            assertEquals(ExecutionStatus.FA, rejected.getStateList().get(1).getStatus());
            assertEquals(ExecutionStatus.SU, rejected.getCompensationStatus());
            assertEquals(ExecutionStatus.SU, accepted.getStatus());
            assertNull(accepted.getCompensationStatus());
            assertEquals(2, checks.get());
            calls.sort(String::compareTo);
            assertEquals(Arrays.asList("create/B", "restore/A"), calls);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cannotReplaceAnAlreadyBoundVersion() {
        AtomicInteger calls = new AtomicInteger();
        Saga<String> saga = factory.create("order", String.class)
                .version("1")
                .step("pay")
                .actionVoid(id -> calls.incrementAndGet())
                .build();
        assertThrows(IllegalStateException.class, () -> factory.create("order", String.class)
                .version("1")
                .step("pay")
                .actionVoid(id -> {})
                .build());
        StateMachineImpl sameName = new StateMachineImpl();
        sameName.setName(saga.execute("A").getStateMachine().getName());
        sameName.setTenantId(config.getDefaultTenantId());
        assertThrows(IllegalStateException.class, () -> config.getStateMachineRepository()
                .registerStateMachine(sameName));
        assertEquals(ExecutionStatus.SU, saga.execute("B").getStatus());
        assertEquals(2, calls.get());
    }

    @Test
    void concurrentExecutionsKeepSeparateInputsAndRetryCounts() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        List<String> calls = new CopyOnWriteArrayList<>();
        Saga<String> saga = factory.create("payment", String.class)
                .version("1")
                .step("pay")
                .actionVoid(id -> {
                    started.countDown();
                    if (!started.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Second order did not start");
                    }
                    calls.add(id);
                    if (calls.indexOf(id) == calls.lastIndexOf(id)) {
                        throw new IllegalArgumentException("try again");
                    }
                })
                .retry(IllegalArgumentException.class, 1)
                .build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<StateMachineInstance> a = pool.submit(() -> saga.execute("key-A", "A"));
            Future<StateMachineInstance> b = pool.submit(() -> saga.execute("key-B", "B"));
            assertEquals(ExecutionStatus.SU, a.get(10, TimeUnit.SECONDS).getStatus());
            assertEquals(ExecutionStatus.SU, b.get(10, TimeUnit.SECONDS).getStatus());
            assertEquals("key-A", a.get().getBusinessKey());
            assertEquals("key-B", b.get().getBusinessKey());
            calls.sort(String::compareTo);
            assertEquals(Arrays.asList("A", "A", "B", "B"), calls);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void interruptionDuringBackoffDoesNotIssueAnotherDebit() {
        AtomicInteger calls = new AtomicInteger();
        Saga<String> saga = factory.create("charge", String.class)
                .version("1")
                .step("pay")
                .actionVoid(id -> {
                    calls.incrementAndGet();
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("connection lost");
                })
                .retry(IllegalStateException.class, 1, Duration.ofSeconds(1))
                .build();
        try {
            StateMachineInstance failed = saga.execute("A");
            assertNotEquals(ExecutionStatus.SU, failed.getStatus());
            assertEquals(1, calls.get());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
