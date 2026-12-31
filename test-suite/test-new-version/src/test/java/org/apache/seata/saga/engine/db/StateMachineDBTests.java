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
package org.apache.seata.saga.engine.db;

import org.apache.seata.common.LockAndCallback;
import org.apache.seata.common.SagaCostPrint;
import org.apache.seata.common.exception.FrameworkErrorCode;
import org.apache.seata.common.exception.StoreException;
import org.apache.seata.common.loader.EnhancedServiceLoader;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.exception.TransactionException;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.model.TransactionManager;
import org.apache.seata.core.rpc.netty.RmNettyRemotingClient;
import org.apache.seata.core.rpc.netty.TmNettyRemotingClient;
import org.apache.seata.saga.engine.AsyncCallback;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.annotation.PaymentResult;
import org.apache.seata.saga.engine.annotation.SagaFlow;
import org.apache.seata.saga.engine.builder.Outcome;
import org.apache.seata.saga.engine.builder.Saga;
import org.apache.seata.saga.engine.builder.SagaBuilder;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.engine.config.DbStateMachineConfig;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.impl.DefaultStateMachineConfig;
import org.apache.seata.saga.engine.mock.DemoService.Engineer;
import org.apache.seata.saga.engine.mock.DemoService.People;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.rm.StateMachineEngineHolder;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.apache.seata.server.coordinator.DefaultCoordinator;
import org.apache.seata.server.session.SessionHolder;
import org.apache.seata.tm.TransactionManagerHolder;
import org.apache.seata.tm.api.GlobalTransaction;
import org.apache.seata.tm.api.GlobalTransactionContext;
import org.apache.seata.tm.api.transaction.TransactionHookAdapter;
import org.apache.seata.tm.api.transaction.TransactionHookManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.ClassPathXmlApplicationContext;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * State machine tests with db log store
 *
 */
public class StateMachineDBTests extends AbstractServerTest {

    private static StateMachineEngine stateMachineEngine;
    private static ScheduledFuture<?> delayedCoordinatorTask;

    private static int sleepTime = 1500;

    private static int sleepTimeLong = 2500;

    @BeforeAll
    public static void initApplicationContext() throws ReflectiveOperationException {
        TransactionManagerHolder.set(EnhancedServiceLoader.load(TransactionManager.class));
        startSeataServer();
        delayedCoordinatorTask =
                getScheduler(getTestCoordinator(), "syncProcessing").schedule(() -> {}, 1, TimeUnit.DAYS);
        TmNettyRemotingClient.getInstance().destroy();
        RmNettyRemotingClient.getInstance().destroy();
        ApplicationContext applicationContext =
                new ClassPathXmlApplicationContext("classpath:saga/spring/statemachine_engine_db_test.xml");
        stateMachineEngine = applicationContext.getBean("stateMachineEngine", StateMachineEngine.class);
        StateMachineEngineHolder.setStateMachineEngine(stateMachineEngine);
    }

    @AfterAll
    public static void destroy() throws ReflectiveOperationException {
        DefaultCoordinator coordinator = getTestCoordinator();
        try {
            stopSeataServer();
            if (coordinator != null) {
                for (String name : new String[] {
                    "syncProcessing",
                    "retryRollbacking",
                    "retryCommitting",
                    "asyncCommitting",
                    "timeoutCheck",
                    "undoLogDelete"
                }) {
                    Assertions.assertTrue(
                            getScheduler(coordinator, name).isTerminated(),
                            name + " must terminate before RM disconnect");
                }
            }
            if (delayedCoordinatorTask != null) {
                Assertions.assertTrue(
                        delayedCoordinatorTask.isCancelled(), "Queued coordinator retry must be cancelled");
            }
        } finally {
            TmNettyRemotingClient.getInstance().destroy();
            RmNettyRemotingClient.getInstance().destroy();
        }
    }

    private static ScheduledThreadPoolExecutor getScheduler(DefaultCoordinator coordinator, String name)
            throws ReflectiveOperationException {
        Field field = DefaultCoordinator.class.getDeclaredField(name);
        field.setAccessible(true);
        return (ScheduledThreadPoolExecutor) field.get(coordinator);
    }

    private GlobalTransaction getGlobalTransaction(StateMachineInstance instance) {
        GlobalTransaction globalTransaction = null;
        Map<String, Object> params = instance.getContext();
        if (params != null) {
            globalTransaction = (GlobalTransaction) params.get(DomainConstants.VAR_NAME_GLOBAL_TX);
        }
        if (globalTransaction == null) {
            try {
                globalTransaction = GlobalTransactionContext.reload(instance.getId());
            } catch (TransactionException e) {
                e.printStackTrace();
            }
        }
        return globalTransaction;
    }

    @Test
    public void javaAndJsonDefinitionsShareTheSameCoordinator() throws Exception {
        List<String> calls = new ArrayList<>();
        List<GlobalStatus> active = new ArrayList<>();
        List<String> resources = new ArrayList<>();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("order", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> {
                    calls.add("stock/" + id);
                    active.add(GlobalTransactionContext.reload(RootContext.getXID())
                            .getStatus());
                })
                .compensateVoid(id -> calls.add("restore/" + id))
                .step("pay")
                .actionVoid(id -> {
                    calls.add("pay/" + id);
                    SessionHolder.findGlobalSession(RootContext.getXID())
                            .getBranchSessions()
                            .forEach(branch -> resources.add(branch.getResourceId()));
                    if ("B".equals(id)) {
                        throw new IllegalArgumentException("declined");
                    }
                })
                .rollbackOn(IllegalArgumentException.class)
                .build();
        StateMachineInstance json = stateMachineEngine.start("simpleTestStateMachine", null, new HashMap<>());
        DbStateMachineConfig config = (DbStateMachineConfig) stateMachineEngine.getStateMachineConfig();
        boolean previouslyEnabled = config.isSagaBranchRegisterEnable();
        StateMachineInstance success;
        StateMachineInstance rejected;
        try {
            config.setSagaBranchRegisterEnable(true);
            success = orders.execute("A");
            rejected = orders.execute("B");
        } finally {
            config.setSagaBranchRegisterEnable(previouslyEnabled);
        }

        Assertions.assertEquals(ExecutionStatus.SU, json.getStatus());
        Assertions.assertEquals(ExecutionStatus.SU, success.getStatus());
        Assertions.assertEquals(ExecutionStatus.SU, rejected.getCompensationStatus());
        Assertions.assertEquals(Arrays.asList("stock/A", "pay/A", "stock/B", "pay/B", "restore/B"), calls);
        Assertions.assertEquals(Arrays.asList(GlobalStatus.Begin, GlobalStatus.Begin), active);
        Assertions.assertEquals(
                Arrays.asList("java:order@1#stock", "java:order@1#pay", "java:order@1#stock", "java:order@1#pay"),
                resources);
        Assertions.assertEquals(
                GlobalStatus.Finished, getGlobalTransaction(success).getStatus());
        Assertions.assertEquals(
                GlobalStatus.Finished, getGlobalTransaction(rejected).getStatus());
        Assertions.assertNotNull(stateMachineEngine
                .getStateMachineConfig()
                .getStateLangStore()
                .getStateMachineById(json.getMachineId()));
        Assertions.assertNull(stateMachineEngine
                .getStateMachineConfig()
                .getStateLangStore()
                .getStateMachineById(success.getMachineId()));
    }

    @Test
    public void javaRejectedPaymentReportsRollbackAfterRestoringOnlyStock() throws Exception {
        List<String> calls = new ArrayList<>();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("checkout", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> calls.add("stock/" + id))
                .compensateVoid(id -> calls.add("restore/" + id))
                .step("pay")
                .actionWithOutcome(
                        id -> {
                            calls.add("pay/" + id);
                            return false;
                        },
                        paid -> paid ? Outcome.SUCCEEDED : Outcome.REJECTED_AND_COMPENSATE)
                .compensateVoid(id -> calls.add("refund/" + id))
                .step("create")
                .actionVoid(id -> calls.add("create/" + id))
                .build();
        DbStateMachineConfig config = (DbStateMachineConfig) stateMachineEngine.getStateMachineConfig();
        boolean previouslyEnabled = config.isSagaBranchRegisterEnable();
        StateMachineInstance rejected;
        try {
            config.setSagaBranchRegisterEnable(true);
            rejected = orders.execute("C");
        } finally {
            config.setSagaBranchRegisterEnable(previouslyEnabled);
        }

        Assertions.assertEquals(Arrays.asList("stock/C", "pay/C", "restore/C"), calls);
        Assertions.assertEquals(
                ExecutionStatus.FA, rejected.getStateList().get(1).getStatus());
        Assertions.assertEquals(Boolean.FALSE, rejected.getStateList().get(1).getOutputParams());
        Assertions.assertEquals(ExecutionStatus.SU, rejected.getCompensationStatus());
        GlobalTransaction transaction = getGlobalTransaction(rejected);
        Assertions.assertEquals(GlobalStatus.Rollbacked, transaction.getLocalStatus());
        Assertions.assertEquals(GlobalStatus.Finished, transaction.getStatus());
    }

    @Test
    public void javaChoiceCommitsOnlyTheCompletedAlternativeWhenPaymentWasDeclined() throws Exception {
        List<String> calls = new ArrayList<>();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("anotherCard", String.class)
                .version("1")
                .step("stock")
                .actionVoid(id -> calls.add("stock/" + id))
                .compensateVoid(id -> calls.add("restore/" + id))
                .step("pay")
                .branch(
                        id -> {
                            calls.add("pay/" + id);
                            return false;
                        },
                        "create",
                        "card")
                .compensateVoid(id -> calls.add("refund/" + id))
                .step("card")
                .actionVoid(id -> calls.add("card/" + id))
                .next(SagaBuilder.SUCCESS)
                .step("create")
                .actionVoid(id -> calls.add("create/" + id))
                .build();
        DbStateMachineConfig config = (DbStateMachineConfig) stateMachineEngine.getStateMachineConfig();
        boolean previouslyEnabled = config.isSagaBranchRegisterEnable();
        StateMachineInstance redirected;
        try {
            config.setSagaBranchRegisterEnable(true);
            redirected = orders.execute("E");
        } finally {
            config.setSagaBranchRegisterEnable(previouslyEnabled);
        }
        Assertions.assertEquals(Arrays.asList("stock/E", "pay/E", "card/E"), calls);
        Assertions.assertEquals(
                ExecutionStatus.FA, redirected.getStateList().get(1).getStatus());
        Assertions.assertEquals(Boolean.FALSE, redirected.getStateList().get(1).getOutputParams());
        Assertions.assertEquals(ExecutionStatus.SU, redirected.getStatus());
        Assertions.assertNull(redirected.getCompensationStatus());
        GlobalTransaction transaction = getGlobalTransaction(redirected);
        Assertions.assertEquals(GlobalStatus.Committed, transaction.getLocalStatus());
        Assertions.assertEquals(GlobalStatus.Finished, transaction.getStatus());
    }

    @Test
    public void duplicateJavaBusinessKeyClosesOnlyTheLosingTransaction() throws Exception {
        List<String> calls = new ArrayList<>();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("keyedCheckout", String.class)
                .version("1")
                .step("stock")
                .actionVoid(calls::add)
                .step("confirm")
                .awaitPayment()
                .build();
        StateMachineInstance waiting = orders.execute("keyed-order", "A");
        Assertions.assertEquals(ExecutionStatus.WA, waiting.getStatus());
        List<String> duplicate = new ArrayList<>();
        TransactionHookManager.registerHook(new TransactionHookAdapter() {
            @Override
            public void afterBegin() {
                duplicate.add(RootContext.getXID());
            }
        });
        try {
            Assertions.assertThrows(StoreException.class, () -> orders.execute("keyed-order", "A"));
        } finally {
            TransactionHookManager.clear();
        }
        Assertions.assertEquals(1, duplicate.size());
        Assertions.assertNotEquals(waiting.getId(), duplicate.get(0));
        Assertions.assertEquals(
                GlobalStatus.Finished,
                GlobalTransactionContext.reload(duplicate.get(0)).getStatus());
        Assertions.assertEquals(
                GlobalStatus.CommitRetrying, getGlobalTransaction(waiting).getStatus());
        Assertions.assertNull(RootContext.getXID());
        StateInstance step = waiting.getStateList().get(1);
        StateMachineInstance resumed =
                SagaFlow.resumePayment(stateMachineEngine, waiting.getId(), step.getId(), PaymentResult.PAID);
        Assertions.assertEquals(ExecutionStatus.SU, resumed.getStatus());
        Assertions.assertEquals(Arrays.asList("A"), calls);
    }

    @Test
    public void javaCardPaymentWaitsForConfirmationBeforeFinishingTheOriginalTransaction() throws Exception {
        List<String> calls = new ArrayList<>();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("anotherCard", String.class)
                .version("2")
                .step("stock")
                .actionVoid(id -> calls.add("stock/" + id))
                .compensateVoid(id -> calls.add("restore/" + id))
                .step("pay")
                .branch(
                        id -> {
                            calls.add("pay/" + id);
                            return false;
                        },
                        "create",
                        "card")
                .compensateVoid(id -> calls.add("refund/" + id))
                .step("card")
                .actionVoid(id -> calls.add("card/" + id))
                .step("await")
                .awaitPayment()
                .step("create")
                .actionVoid(id -> calls.add("create/" + id + "/" + RootContext.getXID()))
                .build();
        DbStateMachineConfig config = (DbStateMachineConfig) stateMachineEngine.getStateMachineConfig();
        boolean previouslyEnabled = config.isSagaBranchRegisterEnable();
        try {
            config.setSagaBranchRegisterEnable(true);
            StateMachineInstance waiting = orders.execute("F");
            String xid = waiting.getId();
            GlobalTransaction transaction = getGlobalTransaction(waiting);
            Assertions.assertEquals(ExecutionStatus.WA, waiting.getStatus());
            Assertions.assertFalse(waiting.isRunning());
            Assertions.assertNull(RootContext.getXID());
            Assertions.assertEquals(GlobalStatus.CommitRetrying, transaction.getLocalStatus());
            Assertions.assertEquals(GlobalStatus.CommitRetrying, transaction.getStatus());

            // A TC retry must leave the same wait in place until the payment provider confirms it.
            StateMachineInstance retried = stateMachineEngine.forward(xid, null);
            Assertions.assertEquals(ExecutionStatus.WA, retried.getStatus());
            Assertions.assertEquals(4, retried.getStateList().size());
            StateInstance pending = retried.getStateList().get(3);
            Assertions.assertEquals("await", pending.getName());
            Assertions.assertEquals(ExecutionStatus.WA, pending.getStatus());
            Assertions.assertEquals(waiting.getStateList().get(3).getId(), pending.getId());
            Assertions.assertEquals(Arrays.asList("stock/F", "pay/F", "card/F"), calls);

            StateMachineInstance resumed =
                    SagaFlow.resumePayment(stateMachineEngine, xid, pending.getId(), PaymentResult.PAID);
            Assertions.assertEquals(xid, resumed.getId());
            Assertions.assertEquals(ExecutionStatus.SU, resumed.getStatus());
            Assertions.assertNull(resumed.getCompensationStatus());
            Assertions.assertEquals(Arrays.asList("stock/F", "pay/F", "card/F", "create/F/" + xid), calls);
            Assertions.assertEquals(GlobalStatus.Finished, transaction.getStatus());
            Assertions.assertNull(RootContext.getXID());
        } finally {
            config.setSagaBranchRegisterEnable(previouslyEnabled);
        }
    }

    @Test
    public void javaUnknownPaymentReportsCommitRetryingToCoordinator() {
        AtomicBoolean confirmed = new AtomicBoolean();
        Saga<String> orders = new SagaFactory(stateMachineEngine)
                .create("checkout", String.class)
                .version("2")
                .step("pay")
                .actionWithOutcome(id -> confirmed.getAndSet(true), paid -> paid ? Outcome.SUCCEEDED : Outcome.UNKNOWN)
                .build();

        StateMachineInstance stopped = orders.execute("D");
        Assertions.assertEquals(ExecutionStatus.UN, stopped.getStatus());
        Assertions.assertNull(stopped.getCompensationStatus());
        Assertions.assertEquals(Boolean.FALSE, stopped.getStateList().get(0).getOutputParams());
        // Check the initial report response. A later TC retry can already have confirmed the payment.
        Assertions.assertEquals(
                GlobalStatus.CommitRetrying, getGlobalTransaction(stopped).getLocalStatus());
    }

    @Test
    public void testSimpleStateMachine() {

        stateMachineEngine.start("simpleTestStateMachine", null, new HashMap<>());
    }

    @Test
    public void testSimpleStateMachineWithChoice() throws Exception {
        String stateMachineName = "simpleChoiceTestStateMachine";

        SagaCostPrint.executeAndPrint("3-1", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 1);

            stateMachineEngine.start(stateMachineName, null, paramMap);
        });

        SagaCostPrint.executeAndPrint("3-2", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 2);

            stateMachineEngine.start(stateMachineName, null, paramMap);
        });
    }

    @Test
    public void testSimpleStateMachineWithChoiceNoDefault() throws Exception {
        String stateMachineName = "simpleChoiceNoDefaultTestStateMachine";

        try {
            SagaCostPrint.executeAndPrint("3-3", () -> {
                Map<String, Object> paramMap = new HashMap<>(1);
                paramMap.put("a", 3);

                stateMachineEngine.start(stateMachineName, null, paramMap);
            });
        } catch (EngineExecutionException e) {
            Assertions.assertEquals(FrameworkErrorCode.StateMachineNoChoiceMatched, e.getErrcode());
            e.printStackTrace(System.out);
        }
    }

    @Test
    public void testSimpleStateMachineWithChoiceAndEnd() throws Exception {
        String stateMachineName = "simpleChoiceAndEndTestStateMachine";

        SagaCostPrint.executeAndPrint("3-4", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 1);

            stateMachineEngine.start(stateMachineName, null, paramMap);
        });

        SagaCostPrint.executeAndPrint("3-5", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 3);

            stateMachineEngine.start(stateMachineName, null, paramMap);
        });
    }

    @Test
    public void testSimpleInputAssignmentStateMachine() throws Exception {
        String stateMachineName = "simpleInputAssignmentStateMachine";

        SagaCostPrint.executeAndPrint("3-6", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 1);

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            String businessKey = inst.getStateList().get(0).getBusinessKey();
            Assertions.assertNotNull(businessKey);
            System.out.println("====== businessKey :" + businessKey);

            String contextBusinessKey = (String) inst.getEndParams()
                    .get(inst.getStateList().get(0).getName() + DomainConstants.VAR_NAME_BUSINESSKEY);
            Assertions.assertNotNull(contextBusinessKey);
            System.out.println("====== context businessKey :" + businessKey);
        });
    }

    @Test
    public void testSimpleCatchesStateMachine() throws Exception {
        String stateMachineName = "simpleCachesStateMachine";

        SagaCostPrint.executeAndPrint("3-7", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.FA, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.Finished, globalTransaction.getStatus());
        });
    }

    @Test
    public void testSimpleRetryStateMachine() throws Exception {
        String stateMachineName = "simpleRetryStateMachine";

        SagaCostPrint.executeAndPrint("3-8", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.FA, inst.getStatus());
        });
    }

    @Test
    public void testStatusMatchingStateMachine() throws Exception {
        String stateMachineName = "simpleStatusMatchingStateMachine";

        SagaCostPrint.executeAndPrint("3-9", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println(globalTransaction.getStatus());
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Test
    public void testStateMachineWithComplexParams() throws Exception {
        String stateMachineName = "simpleStateMachineWithComplexParamsJackson";

        SagaCostPrint.executeAndPrint("3-10", () -> {
            People people = new People();
            people.setName("lilei");
            people.setAge(18);

            Engineer engineer = new Engineer();
            engineer.setName("programmer");

            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("people", people);
            paramMap.put("career", engineer);

            StateMachineInstance instance = stateMachineEngine.start(stateMachineName, null, paramMap);

            People peopleResult = (People) instance.getEndParams().get("complexParameterMethodResult");
            Assertions.assertNotNull(peopleResult);
            Assertions.assertEquals(people.getName(), peopleResult.getName());

            Assertions.assertEquals(ExecutionStatus.SU, instance.getStatus());
        });
    }

    @Test
    public void testCompensationStateMachine() throws Exception {
        String stateMachineName = "simpleCompensationStateMachine";

        SagaCostPrint.executeAndPrint("3-11", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
            Assertions.assertEquals(ExecutionStatus.SU, inst.getCompensationStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            // End with Rollbacked = Finished
            Assertions.assertEquals(GlobalStatus.Finished, globalTransaction.getStatus());
        });
    }

    @Test
    public void testCompensationAndSubStateMachine() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine";

        SagaCostPrint.executeAndPrint("3-12", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 2);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Test
    public void testCompensationAndSubStateMachineLayout() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine_layout";

        SagaCostPrint.executeAndPrint("3-13", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 2);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Test
    @Disabled("FIXME: Sometimes it takes a lot of time")
    public void testCompensationStateMachineForRecovery() throws Exception {
        String stateMachineName = "simpleCompensationStateMachineForRecovery";

        SagaCostPrint.executeAndPrint("3-14", () -> {
            Map<String, Object> paramMap = new HashMap<>();
            paramMap.put("a", 1);
            paramMap.put("fooThrowExceptionRandomly", "true");
            paramMap.put("barThrowExceptionRandomly", "true");
            paramMap.put("compensateFooThrowExceptionRandomly", "true");
            paramMap.put("compensateBarThrowExceptionRandomly", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());

            // waiting for global transaction recover
            while (!(ExecutionStatus.SU.equals(inst.getStatus())
                    || ExecutionStatus.SU.equals(inst.getCompensationStatus()))) {
                System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());
                Thread.sleep(1000);
                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(inst.getId());
            }
        });
    }

    @Test
    public void testReloadStateMachineInstance() {
        StateMachineInstance instance = stateMachineEngine
                .getStateMachineConfig()
                .getStateLogStore()
                .getStateMachineInstance("10.15.232.93:8091:2019567124");
        System.out.println(instance);
    }

    @Test
    public void testSimpleStateMachineWithAsyncState() throws Exception {
        String stateMachineName = "simpleStateMachineWithAsyncState";

        SagaCostPrint.executeAndPrint("3-15", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 1);

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());

            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        });
    }

    @Test
    public void testSimpleCatchesStateMachineAsync() throws Exception {
        String stateMachineName = "simpleCachesStateMachine";

        SagaCostPrint.executeAndPrint("3-16", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.FA, inst.getStatus());
        });
    }

    @Test
    public void testSimpleRetryStateMachineAsync() throws Exception {
        String stateMachineName = "simpleRetryStateMachine";

        SagaCostPrint.executeAndPrint("3-17", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.FA, inst.getStatus());
        });
    }

    @Test
    public void testStatusMatchingStateMachineAsync() throws Exception {
        String stateMachineName = "simpleStatusMatchingStateMachine";

        SagaCostPrint.executeAndPrint("3-18", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Disabled("https://github.com/seata/seata/issues/2564")
    public void testCompensationStateMachineAsync() throws Exception {
        String stateMachineName = "simpleCompensationStateMachine";

        SagaCostPrint.executeAndPrint("3-19", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
            Assertions.assertEquals(ExecutionStatus.SU, inst.getCompensationStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.Finished, globalTransaction.getStatus());
        });
    }

    @Test
    @Disabled("https://github.com/seata/seata/issues/2414#issuecomment-639546811")
    public void simpleChoiceTestStateMachineAsyncConcurrently() throws Exception {
        String stateMachineName = "simpleCompensationStateMachine";

        final int l1 = 10, l2 = 10;
        final CountDownLatch countDownLatch = new CountDownLatch(l1 * l2);
        final List<Exception> exceptions = new ArrayList<>();

        final AsyncCallback asyncCallback = new AsyncCallback() {
            @Override
            public void onFinished(ProcessContext context, StateMachineInstance stateMachineInstance) {
                countDownLatch.countDown();
            }

            @Override
            public void onError(ProcessContext context, StateMachineInstance stateMachineInstance, Exception exp) {
                exceptions.add(exp);
                countDownLatch.countDown();
            }
        };

        long start = System.nanoTime();
        for (int i = 0; i < l1; i++) {
            final int iValue = i;
            Thread t = new Thread(() -> {
                for (int j = 0; j < l2; j++) {
                    try {
                        SagaCostPrint.executeAndPrint("3-20_" + iValue + "-" + j, () -> {
                            Map<String, Object> paramMap = new HashMap<>(2);
                            paramMap.put("a", 1);
                            paramMap.put("barThrowException", "false");

                            try {
                                stateMachineEngine.startAsync(stateMachineName, null, paramMap, asyncCallback);
                            } catch (Exception e) {
                                exceptions.add(e);
                                countDownLatch.countDown();
                            }
                        });
                    } catch (Exception e) {
                        throw new RuntimeException("startAsync failed", e);
                    }
                }
            });
            t.start();
        }

        countDownLatch.await(10000, TimeUnit.MILLISECONDS);

        long cost = (System.nanoTime() - start) / 1000_000;
        System.out.println("====== cost3-20: " + cost + " ms");

        if (exceptions.size() > 0) {
            Assertions.fail(exceptions.get(0));
        }
    }

    @Test
    @Disabled("https://github.com/seata/seata/issues/2414#issuecomment-651526068")
    public void testCompensationAndSubStateMachineAsync() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine";

        SagaCostPrint.executeAndPrint("3-21", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 2);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Test
    @Disabled("https://github.com/seata/seata/issues/2414#issuecomment-640432396")
    public void testCompensationAndSubStateMachineAsyncWithLayout() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine_layout";

        SagaCostPrint.executeAndPrint("3-22", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 2);
            paramMap.put("barThrowException", "true");

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            Assertions.assertEquals(GlobalStatus.CommitRetrying, globalTransaction.getStatus());
        });
    }

    @Test
    public void testAsyncStartSimpleStateMachineWithAsyncState() throws Exception {
        String stateMachineName = "simpleStateMachineWithAsyncState";

        SagaCostPrint.executeAndPrint("3-23", () -> {
            Map<String, Object> paramMap = new HashMap<>(1);
            paramMap.put("a", 1);

            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());
        });

        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }

    @Test
    @Disabled("FIXME: Sometimes it takes a lot of time")
    public void testStateMachineTransTimeout() throws Exception {
        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(1500);

        // first state timeout
        Map<String, Object> paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout rollback after state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTime);
        doTestStateMachineTransTimeout(paramMap, 1);

        // timeout rollback before state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTimeLong);
        doTestStateMachineTransTimeout(paramMap, 2);

        // timeout rollback after state machine finished (first state fail)
        paramMap.put("fooSleepTime", sleepTime);
        paramMap.put("fooThrowException", "true");
        doTestStateMachineTransTimeout(paramMap, 3);

        // timeout rollback before state machine finished (first state fail)
        paramMap.put("fooSleepTime", sleepTimeLong);
        paramMap.put("fooThrowException", "true");
        doTestStateMachineTransTimeout(paramMap, 4);

        // last state timeout
        paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout rollback after state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTime);
        doTestStateMachineTransTimeout(paramMap, 5);

        // timeout rollback before state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTimeLong);
        doTestStateMachineTransTimeout(paramMap, 6);

        // timeout rollback after state machine finished (last state fail)
        paramMap.put("barSleepTime", sleepTime);
        paramMap.put("barThrowException", "true");
        doTestStateMachineTransTimeout(paramMap, 7);

        // timeout rollback before state machine finished (last state fail)
        paramMap.put("barSleepTime", sleepTimeLong);
        paramMap.put("barThrowException", "true");
        doTestStateMachineTransTimeout(paramMap, 8);

        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(60000 * 30);
    }

    @Test
    @Disabled("FIXME: Sometimes it takes a lot of time")
    public void testStateMachineTransTimeoutAsync() throws Exception {
        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(1500);

        // first state timeout
        Map<String, Object> paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout rollback after state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTime);
        doTestStateMachineTransTimeoutAsync(paramMap, 1);

        // timeout rollback before state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTimeLong);
        doTestStateMachineTransTimeoutAsync(paramMap, 2);

        // timeout rollback after state machine finished (first state fail)
        paramMap.put("fooSleepTime", sleepTime);
        paramMap.put("fooThrowException", "true");
        doTestStateMachineTransTimeoutAsync(paramMap, 3);

        // timeout rollback before state machine finished (first state fail)
        paramMap.put("fooSleepTime", sleepTimeLong);
        paramMap.put("fooThrowException", "true");
        doTestStateMachineTransTimeoutAsync(paramMap, 4);

        // last state timeout
        paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout rollback after state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTime);
        doTestStateMachineTransTimeoutAsync(paramMap, 5);

        // timeout rollback before state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTimeLong);
        doTestStateMachineTransTimeoutAsync(paramMap, 6);

        // timeout rollback after state machine finished (last state fail)
        paramMap.put("barSleepTime", sleepTime);
        paramMap.put("barThrowException", "true");
        doTestStateMachineTransTimeoutAsync(paramMap, 7);

        // timeout rollback before state machine finished (last state fail)
        paramMap.put("barSleepTime", sleepTimeLong);
        paramMap.put("barThrowException", "true");
        doTestStateMachineTransTimeoutAsync(paramMap, 8);

        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(60000 * 30);
    }

    @Test
    public void testStateMachineRecordFailed() throws Exception {
        String stateMachineName = "simpleTestStateMachine";
        String businessKey = "bizKey";

        SagaCostPrint.executeAndPrint("3-24", () -> {
            Assertions.assertDoesNotThrow(() ->
                    stateMachineEngine.startWithBusinessKey(stateMachineName, null, businessKey, new HashMap<>()));
        });

        SagaCostPrint.executeAndPrint("3-25", () -> {
            // use same biz key to mock exception
            Assertions.assertThrows(
                    StoreException.class,
                    () -> stateMachineEngine.startWithBusinessKey(
                            stateMachineName, null, businessKey, new HashMap<>()));
            Assertions.assertNull(RootContext.getXID());
        });
    }

    @Test
    public void testSimpleRetryStateAsUpdateMode() throws Exception {
        String stateMachineName = "simpleUpdateStateMachine";

        SagaCostPrint.executeAndPrint("3-26", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(2, inst.getStateList().size());
        });
    }

    @Test
    @Disabled("FIXME")
    public void testSimpleCompensateStateAsUpdateMode() throws Exception {
        String stateMachineName = "simpleUpdateStateMachine";

        SagaCostPrint.executeAndPrint("3-27", () -> {
            Map<String, Object> paramMap = new HashMap<>(3);
            paramMap.put("a", 2);
            paramMap.put("barThrowException", "true");
            paramMap.put("compensateBarThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertNotNull(inst.getException());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            // FIXME: some times, the size is 4
            Assertions.assertEquals(3, inst.getStateList().size());
        });
    }

    @Test
    public void testSimpleSubRetryStateAsUpdateMode() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine";

        SagaCostPrint.executeAndPrint("3-28", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 3);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(2, inst.getStateList().size());
        });
    }

    @Test
    public void testSimpleSubCompensateStateAsUpdateMode() throws Exception {
        String stateMachineName = "simpleStateMachineWithCompensationAndSubMachine";

        SagaCostPrint.executeAndPrint("3-29", () -> {
            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 4);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(2, inst.getStateList().size());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoop() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-30", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 1);
            paramMap.put("collection", loopList);

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoopForward() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-31", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(3);
            paramMap.put("a", 1);
            paramMap.put("collection", loopList);
            paramMap.put("fooThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoopCompensate() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-32", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(3);
            paramMap.put("a", 1);
            paramMap.put("collection", loopList);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
            Assertions.assertEquals(ExecutionStatus.SU, inst.getCompensationStatus());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoopCompensateForRecovery() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-33", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(4);
            paramMap.put("a", 1);
            paramMap.put("collection", loopList);
            paramMap.put("barThrowException", "true");
            paramMap.put("compensateFooThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getCompensationStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getCompensationStatus());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoopSubMachine() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-34", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(2);
            paramMap.put("a", 2);
            paramMap.put("collection", loopList);

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());
        });
    }

    @Test
    public void testSimpleStateMachineWithLoopSubMachineForward() throws Exception {
        String stateMachineName = "simpleLoopTestStateMachine";

        SagaCostPrint.executeAndPrint("3-35", () -> {
            List<Integer> loopList = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                loopList.add(i);
            }

            Map<String, Object> paramMap = new HashMap<>(3);
            paramMap.put("a", 2);
            paramMap.put("collection", loopList);
            paramMap.put("barThrowException", "true");

            StateMachineInstance inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());

            Thread.sleep(sleepTime);

            inst = stateMachineEngine.getStateMachineConfig().getStateLogStore().getStateMachineInstance(inst.getId());
            Assertions.assertEquals(ExecutionStatus.UN, inst.getStatus());
        });
    }

    private void doTestStateMachineTransTimeout(Map<String, Object> paramMap, int i) throws Exception {
        String stateMachineName = "simpleCompensationStateMachine";

        SagaCostPrint.executeAndPrint("3-36-" + i, () -> {
            StateMachineInstance inst;
            try {
                inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            } catch (EngineExecutionException e) {
                e.printStackTrace();

                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(e.getStateMachineInstanceId());
            }

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());

            // waiting for global transaction recover
            while (!ExecutionStatus.SU.equals(inst.getCompensationStatus())) {
                System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());
                Thread.sleep(2500);
                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(inst.getId());
            }

            Assertions.assertTrue(
                    ExecutionStatus.UN.equals(inst.getStatus()) || ExecutionStatus.SU.equals(inst.getStatus()));
            Assertions.assertEquals(ExecutionStatus.SU, inst.getCompensationStatus());
        });
    }

    private void doTestStateMachineTransTimeoutAsync(Map<String, Object> paramMap, int i) throws Exception {
        String stateMachineName = "simpleCompensationStateMachine";

        SagaCostPrint.executeAndPrint("3-37-" + i, () -> {
            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());

            // waiting for global transaction recover
            while (!ExecutionStatus.SU.equals(inst.getCompensationStatus())) {
                System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());
                Thread.sleep(2500);
                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(inst.getId());
            }

            Assertions.assertTrue(
                    ExecutionStatus.UN.equals(inst.getStatus()) || ExecutionStatus.SU.equals(inst.getStatus()));
            Assertions.assertEquals(ExecutionStatus.SU, inst.getCompensationStatus());
        });
    }

    @Test
    @Disabled("FIXME")
    public void testStateMachineCustomRecoverStrategyOnTimeout() throws Exception {
        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(1500);

        // first state timeout
        Map<String, Object> paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout forward after state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTime);
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 1);

        // timeout forward before state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTimeLong);
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 2);

        // timeout forward after state machine finished (first state fail randomly)
        paramMap.put("fooSleepTime", sleepTime);
        paramMap.put("fooThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 3);

        // timeout forward before state machine finished (first state fail randomly)
        paramMap.put("fooSleepTime", sleepTimeLong);
        paramMap.put("fooThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 4);

        // last state timeout
        paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout forward after state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTime);
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 5);

        // timeout forward before state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTimeLong);
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 6);

        // timeout forward after state machine finished (last state fail randomly)
        paramMap.put("barSleepTime", sleepTime);
        paramMap.put("barThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 7);

        // timeout forward before state machine finished (last state fail randomly)
        paramMap.put("barSleepTime", sleepTimeLong);
        paramMap.put("barThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeout(paramMap, 8);

        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(60000 * 30);
    }

    private void doTestStateMachineCustomRecoverStrategyOnTimeout(Map<String, Object> paramMap, int i)
            throws Exception {
        String stateMachineName = "simpleStateMachineWithRecoverStrategy";

        SagaCostPrint.executeAndPrint("3-38-" + i, () -> {
            StateMachineInstance inst;
            try {
                inst = stateMachineEngine.start(stateMachineName, null, paramMap);
            } catch (EngineExecutionException e) {
                e.printStackTrace();

                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(e.getStateMachineInstanceId());
            }

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());

            // waiting for global transaction recover
            while (!(ExecutionStatus.SU.equals(inst.getStatus())
                    && GlobalStatus.Finished.equals(globalTransaction.getStatus()))) {
                System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());
                System.out.println("====== StateMachineInstanceStatus: " + inst.getStatus());
                Thread.sleep(2500);
                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(inst.getId());
            }

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());
            Assertions.assertNull(inst.getCompensationStatus());
        });
    }

    @Test
    @Disabled("FIXME")
    public void testStateMachineCustomRecoverStrategyOnTimeoutAsync() throws Exception {
        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(1500);

        // first state timeout
        Map<String, Object> paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout forward after state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTime);
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 1);

        // timeout forward before state machine finished (first state success)
        paramMap.put("fooSleepTime", sleepTimeLong);
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 2);

        // timeout forward after state machine finished (first state fail randomly)
        paramMap.put("fooSleepTime", sleepTime);
        paramMap.put("fooThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 3);

        // timeout forward before state machine finished (first state fail randomly)
        paramMap.put("fooSleepTime", sleepTimeLong);
        paramMap.put("fooThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 4);

        // last state timeout
        paramMap = new HashMap<>(3);
        paramMap.put("a", 1);

        // timeout forward after state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTime);
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 5);

        // timeout forward before state machine finished (last state success)
        paramMap.put("barSleepTime", sleepTimeLong);
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 6);

        // timeout forward after state machine finished (last state fail randomly)
        paramMap.put("barSleepTime", sleepTime);
        paramMap.put("barThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 7);

        // timeout forward before state machine finished (last state fail randomly)
        paramMap.put("barSleepTime", sleepTimeLong);
        paramMap.put("barThrowExceptionRandomly", "true");
        doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(paramMap, 8);

        ((DefaultStateMachineConfig) stateMachineEngine.getStateMachineConfig()).setTransOperationTimeout(60000 * 30);
    }

    private void doTestStateMachineCustomRecoverStrategyOnTimeoutAsync(Map<String, Object> paramMap, int i)
            throws Exception {
        String stateMachineName = "simpleStateMachineWithRecoverStrategy";

        SagaCostPrint.executeAndPrint("3-39-" + i, () -> {
            LockAndCallback lockAndCallback = new LockAndCallback();
            StateMachineInstance inst =
                    stateMachineEngine.startAsync(stateMachineName, null, paramMap, lockAndCallback.getCallback());
            lockAndCallback.waitingForFinish(inst);

            GlobalTransaction globalTransaction = getGlobalTransaction(inst);
            Assertions.assertNotNull(globalTransaction);
            System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());

            // waiting for global transaction recover
            while (!(ExecutionStatus.SU.equals(inst.getStatus())
                    && GlobalStatus.Finished.equals(globalTransaction.getStatus()))) {
                System.out.println("====== GlobalStatus: " + globalTransaction.getStatus());
                System.out.println("====== StateMachineInstanceStatus: " + inst.getStatus());
                Thread.sleep(2500);
                inst = stateMachineEngine
                        .getStateMachineConfig()
                        .getStateLogStore()
                        .getStateMachineInstance(inst.getId());
            }

            Assertions.assertEquals(ExecutionStatus.SU, inst.getStatus());
            Assertions.assertNull(inst.getCompensationStatus());
        });
    }
}
