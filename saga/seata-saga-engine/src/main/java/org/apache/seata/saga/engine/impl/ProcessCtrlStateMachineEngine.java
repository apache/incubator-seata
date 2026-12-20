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
package org.apache.seata.saga.engine.impl;

import org.apache.seata.common.exception.FrameworkErrorCode;
import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.saga.engine.AsyncCallback;
import org.apache.seata.saga.engine.StateMachineConfig;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.exception.ForwardInvalidException;
import org.apache.seata.saga.engine.exception.JavaActionFailure;
import org.apache.seata.saga.engine.pcext.BooleanChoiceState;
import org.apache.seata.saga.engine.pcext.PaymentState;
import org.apache.seata.saga.engine.pcext.ServiceTaskResultMatcher;
import org.apache.seata.saga.engine.pcext.StateInstruction;
import org.apache.seata.saga.engine.pcext.utils.EngineUtils;
import org.apache.seata.saga.engine.pcext.utils.LoopTaskUtils;
import org.apache.seata.saga.engine.pcext.utils.ParameterUtils;
import org.apache.seata.saga.engine.utils.ProcessContextBuilder;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.proctrl.ProcessType;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.State;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachine;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.apache.seata.saga.statelang.domain.StateType;
import org.apache.seata.saga.statelang.domain.TaskState.Loop;
import org.apache.seata.saga.statelang.domain.impl.AbstractTaskState;
import org.apache.seata.saga.statelang.domain.impl.CompensationTriggerStateImpl;
import org.apache.seata.saga.statelang.domain.impl.LoopStartStateImpl;
import org.apache.seata.saga.statelang.domain.impl.ServiceTaskStateImpl;
import org.apache.seata.saga.statelang.domain.impl.StateMachineInstanceImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ProcessCtrl-based state machine engine
 *
 */
public class ProcessCtrlStateMachineEngine implements StateMachineEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProcessCtrlStateMachineEngine.class);

    private StateMachineConfig stateMachineConfig;

    private static void nullSafeCopy(Map<String, Object> srcMap, Map<String, Object> destMap) {
        srcMap.forEach((key, value) -> {
            if (value != null) {
                destMap.put(key, value);
            }
        });
    }

    @Override
    public StateMachineInstance start(String stateMachineName, String tenantId, Map<String, Object> startParams)
            throws EngineExecutionException {

        return startInternal(stateMachineName, tenantId, null, startParams, false, null);
    }

    @Override
    public StateMachineInstance startAsync(
            String stateMachineName, String tenantId, Map<String, Object> startParams, AsyncCallback callback)
            throws EngineExecutionException {

        return startInternal(stateMachineName, tenantId, null, startParams, true, callback);
    }

    @Override
    public StateMachineInstance startWithBusinessKey(
            String stateMachineName, String tenantId, String businessKey, Map<String, Object> startParams)
            throws EngineExecutionException {

        return startInternal(stateMachineName, tenantId, businessKey, startParams, false, null);
    }

    @Override
    public StateMachineInstance startWithBusinessKeyAsync(
            String stateMachineName,
            String tenantId,
            String businessKey,
            Map<String, Object> startParams,
            AsyncCallback callback)
            throws EngineExecutionException {

        return startInternal(stateMachineName, tenantId, businessKey, startParams, true, callback);
    }

    private StateMachineInstance startInternal(
            String stateMachineName,
            String tenantId,
            String businessKey,
            Map<String, Object> startParams,
            boolean async,
            AsyncCallback callback)
            throws EngineExecutionException {
        StateMachineInstance instance = null;
        ProcessContext processContext = null;
        try {
            if (async && !stateMachineConfig.isEnableAsync()) {
                throw new EngineExecutionException(
                        "Asynchronous start is disabled. please set StateMachineConfig.enableAsync=true first.",
                        FrameworkErrorCode.AsynchronousStartDisabled);
            }

            if (StringUtils.isEmpty(tenantId)) {
                tenantId = stateMachineConfig.getDefaultTenantId();
            }

            instance = createMachineInstance(stateMachineName, tenantId, businessKey, startParams);

            ProcessContextBuilder contextBuilder = ProcessContextBuilder.create()
                    .withProcessType(ProcessType.STATE_LANG)
                    .withOperationName(DomainConstants.OPERATION_NAME_START)
                    .withAsyncCallback(callback)
                    .withInstruction(new StateInstruction(stateMachineName, tenantId))
                    .withStateMachineInstance(instance)
                    .withStateMachineConfig(getStateMachineConfig())
                    .withStateMachineEngine(this);

            Map<String, Object> contextVariables;
            if (startParams != null) {
                contextVariables = new ConcurrentHashMap<>(startParams.size());
                nullSafeCopy(startParams, contextVariables);
            } else {
                contextVariables = new ConcurrentHashMap<>();
            }
            instance.setContext(contextVariables);

            contextBuilder.withStateMachineContextVariables(contextVariables);

            contextBuilder.withIsAsyncExecution(async);

            processContext = contextBuilder.build();

            if (instance.getStateMachine().isPersist() && stateMachineConfig.getStateLogStore() != null) {
                stateMachineConfig.getStateLogStore().recordStateMachineStarted(instance, processContext);
            }
            if (StringUtils.isEmpty(instance.getId())) {
                instance.setId(
                        stateMachineConfig.getSeqGenerator().generate(DomainConstants.SEQ_ENTITY_STATE_MACHINE_INST));
            }

            StateInstruction stateInstruction = processContext.getInstruction(StateInstruction.class);
            Loop loop = LoopTaskUtils.getLoopConfig(processContext, stateInstruction.getState(processContext));
            if (null != loop) {
                stateInstruction.setTemporaryState(new LoopStartStateImpl());
            }

            if (async) {
                stateMachineConfig.getAsyncProcessCtrlEventPublisher().publish(processContext);
            } else {
                stateMachineConfig.getProcessCtrlEventPublisher().publish(processContext);
            }

            return instance;
        } finally {
            if (stateMachineConfig.getStateLogStore() != null && instance != null && processContext != null) {
                stateMachineConfig.getStateLogStore().clearUp(processContext);
            }
        }
    }

    private StateMachineInstance createMachineInstance(
            String stateMachineName, String tenantId, String businessKey, Map<String, Object> startParams) {
        StateMachine stateMachine =
                stateMachineConfig.getStateMachineRepository().getStateMachine(stateMachineName, tenantId);
        if (stateMachine == null) {
            throw new EngineExecutionException(
                    "StateMachine[" + stateMachineName + "] is not exists", FrameworkErrorCode.ObjectNotExists);
        }

        StateMachineInstanceImpl inst = new StateMachineInstanceImpl();
        inst.setStateMachine(stateMachine);
        inst.setMachineId(stateMachine.getId());
        inst.setTenantId(tenantId);
        inst.setBusinessKey(businessKey);

        inst.setStartParams(startParams);
        if (startParams != null) {
            if (StringUtils.hasText(businessKey)) {
                startParams.put(DomainConstants.VAR_NAME_BUSINESSKEY, businessKey);
            }

            String parentId = (String) startParams.get(DomainConstants.VAR_NAME_PARENT_ID);
            if (StringUtils.hasText(parentId)) {
                inst.setParentId(parentId);
                startParams.remove(DomainConstants.VAR_NAME_PARENT_ID);
            }
        }

        inst.setStatus(ExecutionStatus.RU);

        inst.setRunning(true);

        inst.setGmtStarted(new Date());
        inst.setGmtUpdated(inst.getGmtStarted());

        return inst;
    }

    @Override
    public StateMachineInstance forward(String stateMachineInstId, Map<String, Object> replaceParams)
            throws EngineExecutionException {
        return forwardInternal(stateMachineInstId, replaceParams, false, false, null);
    }

    @Override
    public StateMachineInstance forwardAsync(
            String stateMachineInstId, Map<String, Object> replaceParams, AsyncCallback callback)
            throws EngineExecutionException {
        return forwardInternal(stateMachineInstId, replaceParams, false, true, callback);
    }

    protected StateMachineInstance forwardInternal(
            String stateMachineInstId,
            Map<String, Object> replaceParams,
            boolean skip,
            boolean async,
            AsyncCallback callback)
            throws EngineExecutionException {

        return forwardInternal(stateMachineInstId, replaceParams, skip, async, callback, null);
    }

    @Override
    public StateMachineInstance forwardFrom(String stateMachineInstId, String expectedStepId) {
        if (!StringUtils.hasLength(expectedStepId)) {
            throw new IllegalArgumentException("Expected a step instance ID");
        }
        return forwardInternal(stateMachineInstId, null, false, false, null, expectedStepId);
    }

    private StateMachineInstance forwardInternal(
            String stateMachineInstId,
            Map<String, Object> replaceParams,
            boolean skip,
            boolean async,
            AsyncCallback callback,
            String expectedStepId) {
        StateMachineInstance stateMachineInstance = reloadStateMachineInstance(stateMachineInstId);

        if (stateMachineInstance == null) {
            throw new ForwardInvalidException(
                    "StateMachineInstance is not exits", FrameworkErrorCode.StateMachineInstanceNotExists);
        }
        boolean javaDefinition = stateMachineInstance.getStateMachine() != null
                && DomainConstants.STATE_MACHINE_TYPE_JAVA.equals(
                        stateMachineInstance.getStateMachine().getType());
        if (javaDefinition && ExecutionStatus.SU.equals(stateMachineInstance.getCompensationStatus())) {
            return stateMachineInstance;
        }
        List<StateInstance> actList = stateMachineInstance.getStateList();
        if (expectedStepId != null
                && (CollectionUtils.isEmpty(actList)
                        || !expectedStepId.equals(
                                CollectionUtils.getLast(actList).getId()))) {
            return stateMachineInstance;
        }
        // The machine row may still say SU when a refund was logged before a crash.
        if (javaDefinition && hasStartedCompensation(stateMachineInstance)) {
            throw new ForwardInvalidException(
                    "Compensation has started for " + stateMachineInstId + ". Resume compensation instead.",
                    FrameworkErrorCode.OperationDenied);
        }

        if (ExecutionStatus.SU.equals(stateMachineInstance.getStatus())
                && stateMachineInstance.getCompensationStatus() == null) {
            return stateMachineInstance;
        }
        ExecutionStatus[] acceptStatus = javaDefinition
                ? new ExecutionStatus[] {ExecutionStatus.FA, ExecutionStatus.UN, ExecutionStatus.RU, ExecutionStatus.WA}
                : new ExecutionStatus[] {ExecutionStatus.FA, ExecutionStatus.UN, ExecutionStatus.RU};
        checkStatus(stateMachineInstance, acceptStatus, null, stateMachineInstance.getStatus(), null, "forward");

        checkJavaRequest(stateMachineInstance, replaceParams);
        if (CollectionUtils.isEmpty(actList)) {
            // The business key may already be committed when dispatch of the first step is lost.
            // checkStatus excludes active owners. A stale owner must also lose the step insert.
            if (javaDefinition
                    && !skip
                    && stateMachineInstance.isRunning()
                    && stateMachineInstance.getStatus() == ExecutionStatus.RU
                    && stateMachineInstance.getStateMachine().isPersist()
                    && stateMachineConfig.getStateLogStore().isStepStartGuarded(stateMachineInstance)) {
                ProcessContext initial = forwardContext(stateMachineInstance, null, replaceParams, async, callback);
                StateInstruction first = new StateInstruction(
                        stateMachineInstance.getStateMachine().getName(), stateMachineInstance.getTenantId());
                dispatchForward(stateMachineInstance, initial, first, async);
                return stateMachineInstance;
            }
            throw new ForwardInvalidException(
                    "StateMachineInstance[id:" + stateMachineInstId
                            + "] has no stateInstance, please start a new StateMachine execution instead",
                    FrameworkErrorCode.OperationDenied);
        }

        StateInstance lastForwardState = findOutLastForwardStateInstance(actList);

        if (lastForwardState == null) {
            throw new ForwardInvalidException(
                    "StateMachineInstance[id:" + stateMachineInstId
                            + "] Cannot find last forward execution stateInstance",
                    FrameworkErrorCode.OperationDenied);
        }

        String originStateName = EngineUtils.getOriginStateName(lastForwardState);
        State lastState = stateMachineInstance.getStateMachine().getState(originStateName);
        if (stateMachineInstance.getStatus() == ExecutionStatus.WA
                && (!(lastState instanceof PaymentState) || !((PaymentState) lastState).isWait())) {
            throw new ForwardInvalidException(
                    "Missing payment wait for " + stateMachineInstId, FrameworkErrorCode.OperationDenied);
        }
        if (lastState instanceof PaymentState && unresolved(lastForwardState)) {
            // TC retries (including skipAndForward) must not be able to manufacture a payment.
            return stateMachineInstance;
        }
        String rejectionRoute = javaDefinition ? resolveJavaRecovery(lastState, lastForwardState) : null;

        ProcessContext context = forwardContext(stateMachineInstance, lastForwardState, replaceParams, async, callback);
        Loop loop = LoopTaskUtils.getLoopConfig(context, lastState);
        if (null != loop && ExecutionStatus.SU.equals(lastForwardState.getStatus())) {
            lastForwardState = LoopTaskUtils.findOutLastNeedForwardStateInstance(context);
        }

        context.setVariable(
                lastForwardState.getName() + DomainConstants.VAR_NAME_RETRIED_STATE_INST_ID, lastForwardState.getId());
        if (StateType.SUB_STATE_MACHINE.equals(lastForwardState.getType())
                && !ExecutionStatus.SU.equals(lastForwardState.getCompensationStatus())) {

            context.setVariable(DomainConstants.VAR_NAME_IS_FOR_SUB_STATMACHINE_FORWARD, true);
        }

        if (!ExecutionStatus.SU.equals(lastForwardState.getStatus()) && !StringUtils.hasLength(rejectionRoute)) {
            lastForwardState.setIgnoreStatus(true);
        }

        try {
            StateInstruction inst = new StateInstruction();
            inst.setTenantId(stateMachineInstance.getTenantId());
            inst.setStateMachineName(stateMachineInstance.getStateMachine().getName());
            if (StringUtils.hasLength(rejectionRoute)) {
                inst.setStateName(rejectionRoute);
            } else if (skip || ExecutionStatus.SU.equals(lastForwardState.getStatus())) {

                String next = null;
                State state = stateMachineInstance
                        .getStateMachine()
                        .getState(EngineUtils.getOriginStateName(lastForwardState));
                if (state instanceof AbstractTaskState) {
                    next = state.getNext();
                }
                if (StringUtils.isEmpty(next)) {
                    LOGGER.warn(
                            "Last Forward execution StateInstance was succeed, and it has not Next State , skip forward "
                                    + "operation");
                    return stateMachineInstance;
                }
                inst.setStateName(next);
            } else {

                if (ExecutionStatus.RU.equals(lastForwardState.getStatus())
                        && !EngineUtils.isTimeout(
                                lastForwardState.getGmtStarted(), stateMachineConfig.getServiceInvokeTimeout())) {
                    throw new EngineExecutionException(
                            "State [" + lastForwardState.getName() + "] is running, operation[forward] denied",
                            FrameworkErrorCode.OperationDenied);
                }

                inst.setStateName(EngineUtils.getOriginStateName(lastForwardState));
            }
            dispatchForward(stateMachineInstance, context, inst, async);
        } catch (EngineExecutionException e) {
            LOGGER.error("Operation [forward] failed", e);
            throw e;
        }
        return stateMachineInstance;
    }

    private ProcessContext forwardContext(
            StateMachineInstance stateMachineInstance,
            StateInstance lastForwardState,
            Map<String, Object> replaceParams,
            boolean async,
            AsyncCallback callback) {
        ProcessContextBuilder contextBuilder = ProcessContextBuilder.create()
                .withProcessType(ProcessType.STATE_LANG)
                .withOperationName(DomainConstants.OPERATION_NAME_FORWARD)
                .withAsyncCallback(callback)
                .withStateMachineInstance(stateMachineInstance)
                .withStateInstance(lastForwardState)
                .withStateMachineConfig(getStateMachineConfig())
                .withStateMachineEngine(this);

        contextBuilder.withIsAsyncExecution(async);

        ProcessContext context = contextBuilder.build();

        Map<String, Object> contextVariables = getStateMachineContextVariables(stateMachineInstance);

        if (replaceParams != null) {
            contextVariables.putAll(replaceParams);
        }
        putBusinessKeyToContextVariables(stateMachineInstance, contextVariables);

        ConcurrentHashMap<String, Object> concurrentContextVariables = new ConcurrentHashMap<>(contextVariables.size());
        nullSafeCopy(contextVariables, concurrentContextVariables);

        context.setVariable(DomainConstants.VAR_NAME_STATEMACHINE_CONTEXT, concurrentContextVariables);
        stateMachineInstance.setContext(concurrentContextVariables);
        return context;
    }

    private void dispatchForward(
            StateMachineInstance stateMachineInstance, ProcessContext context, StateInstruction inst, boolean async) {
        context.setInstruction(inst);

        stateMachineInstance.setStatus(ExecutionStatus.RU);
        stateMachineInstance.setRunning(true);

        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("Operation [forward] started  stateMachineInstance[id:" + stateMachineInstance.getId() + "]");
        }

        if (stateMachineInstance.getStateMachine().isPersist()) {
            stateMachineConfig.getStateLogStore().recordStateMachineRestarted(stateMachineInstance, context);
        }

        Loop loop = LoopTaskUtils.getLoopConfig(context, inst.getState(context));
        if (null != loop) {
            inst.setTemporaryState(new LoopStartStateImpl());
        }

        if (async) {
            stateMachineConfig.getAsyncProcessCtrlEventPublisher().publish(context);
        } else {
            stateMachineConfig.getProcessCtrlEventPublisher().publish(context);
        }
    }

    private static boolean unresolved(StateInstance step) {
        return step.getStatus() == ExecutionStatus.WA
                || step.getStatus() == ExecutionStatus.UN
                || step.getStatus() == ExecutionStatus.RU;
    }

    private static boolean hasStartedCompensation(StateMachineInstance instance) {
        List<StateInstance> history = instance.getStateList();
        return instance.getCompensationStatus() != null
                || (CollectionUtils.isNotEmpty(history)
                        && history.stream()
                                .anyMatch(step -> step.isForCompensation() || step.getCompensationStatus() != null));
    }

    private static void checkJavaRequest(StateMachineInstance instance, Map<String, Object> replacements) {
        // An idempotency key in the request is meaningful only for the original order.
        if (replacements != null
                && replacements.containsKey(DomainConstants.VAR_NAME_JAVA_REQUEST)
                && DomainConstants.STATE_MACHINE_TYPE_JAVA.equals(
                        instance.getStateMachine().getType())) {
            throw new EngineExecutionException(
                    "Cannot replace the original Java Saga request during recovery",
                    FrameworkErrorCode.OperationDenied);
        }
    }

    // A step can be durable while its next dispatch is lost. Resolve the decision before
    // changing any retry flags or merging replacement parameters into the recovered context.
    private static String resolveJavaRecovery(State state, StateInstance step) {
        if (!(state instanceof ServiceTaskResultMatcher) || !(state instanceof AbstractTaskState)) {
            throw new ForwardInvalidException(
                    "Missing Java action " + step.getName(), FrameworkErrorCode.OperationDenied);
        }
        if (state instanceof PaymentState
                && (step.getException() != null
                        || !(step.getOutputParams() instanceof Boolean)
                        || step.getStatus()
                                != (Boolean.TRUE.equals(step.getOutputParams())
                                        ? ExecutionStatus.SU
                                        : ExecutionStatus.FA))) {
            throw new ForwardInvalidException(
                    "Missing or inconsistent payment confirmation for " + step.getName(),
                    FrameworkErrorCode.OperationDenied);
        }
        State next = state.getNext() == null ? null : state.getStateMachine().getState(state.getNext());
        if (next instanceof BooleanChoiceState
                && step.getException() == null
                && (step.getStatus() == ExecutionStatus.SU || step.getStatus() == ExecutionStatus.FA)
                && ((BooleanChoiceState) next).resultOf(step) == null) {
            throw new ForwardInvalidException(
                    "Missing or inconsistent boolean result for " + step.getName(), FrameworkErrorCode.OperationDenied);
        }
        if (step.getStatus() == ExecutionStatus.SU) {
            return null;
        }
        ServiceTaskResultMatcher matcher = (ServiceTaskResultMatcher) state;
        if (step.getStatus() == ExecutionStatus.FA) {
            if (step.getException() == null) {
                if (!StringUtils.hasLength(matcher.getRejectionRoute())) {
                    throw new ForwardInvalidException(
                            "Missing rejection route for " + step.getName(), FrameworkErrorCode.OperationDenied);
                }
                return matcher.getRejectionRoute();
            }
            AbstractTaskState task = (AbstractTaskState) state;
            if (step.getException() instanceof JavaActionFailure) {
                String route = ((JavaActionFailure) step.getException()).getRoute();
                if (StringUtils.hasLength(route)) {
                    if (CollectionUtils.isEmpty(task.getCatches())
                            || task.getCatches().stream().noneMatch(rule -> route.equals(rule.getNext()))) {
                        throw new ForwardInvalidException(
                                "Changed rollback route for " + step.getName(), FrameworkErrorCode.OperationDenied);
                    }
                    return route;
                }
            } else if (CollectionUtils.isNotEmpty(task.getCatches())) {
                // Older summaries do not distinguish a matched rollbackOn from a connection failure.
                throw new ForwardInvalidException(
                        "Missing exception decision for " + step.getName(), FrameworkErrorCode.OperationDenied);
            }
        }
        if (!matcher.isForwardRetryAllowed()) {
            throw new ForwardInvalidException(
                    "Cannot replay " + step.getName()
                            + " without an idempotent action. Reconcile the original result first.",
                    FrameworkErrorCode.OperationDenied);
        }
        return null;
    }

    private Map<String, Object> getStateMachineContextVariables(StateMachineInstance stateMachineInstance) {
        Map<String, Object> contextVariables = stateMachineInstance.getEndParams();
        if (CollectionUtils.isEmpty(contextVariables)) {
            contextVariables = replayContextVariables(stateMachineInstance);
        }
        return contextVariables;
    }

    protected Map<String, Object> replayContextVariables(StateMachineInstance stateMachineInstance) {
        Map<String, Object> contextVariables = new HashMap<>();
        if (stateMachineInstance.getStartParams() != null) {
            contextVariables.putAll(stateMachineInstance.getStartParams());
        }

        List<StateInstance> stateInstanceList = stateMachineInstance.getStateList();
        if (CollectionUtils.isEmpty(stateInstanceList)) {
            return contextVariables;
        }

        for (StateInstance stateInstance : stateInstanceList) {
            Object serviceOutputParams = stateInstance.getOutputParams();
            if (serviceOutputParams != null) {
                ServiceTaskStateImpl state = (ServiceTaskStateImpl)
                        stateMachineInstance.getStateMachine().getState(EngineUtils.getOriginStateName(stateInstance));
                if (state == null) {
                    throw new EngineExecutionException(
                            "Cannot find State by state name [" + stateInstance.getName() + "], may be this is a bug",
                            FrameworkErrorCode.ObjectNotExists);
                }

                if (CollectionUtils.isNotEmpty(state.getOutput())) {
                    try {
                        Map<String, Object> outputVariablesToContext = ParameterUtils.createOutputParams(
                                stateMachineConfig.getExpressionResolver(), state, serviceOutputParams);
                        if (CollectionUtils.isNotEmpty(outputVariablesToContext)) {
                            contextVariables.putAll(outputVariablesToContext);
                        }

                        if (StringUtils.hasLength(stateInstance.getBusinessKey())) {
                            contextVariables.put(
                                    state.getName() + DomainConstants.VAR_NAME_BUSINESSKEY,
                                    stateInstance.getBusinessKey());
                        }
                    } catch (Exception e) {
                        throw new EngineExecutionException(
                                e, "Context variables replay faied", FrameworkErrorCode.ContextVariableReplayFailed);
                    }
                }
            }
        }
        return contextVariables;
    }

    /**
     * Find the last instance of the forward execution state
     *
     * @param stateInstanceList the state instance list
     * @return the state instance
     */
    public StateInstance findOutLastForwardStateInstance(List<StateInstance> stateInstanceList) {
        StateInstance lastForwardStateInstance = null;
        for (int i = stateInstanceList.size() - 1; i >= 0; i--) {
            StateInstance stateInstance = stateInstanceList.get(i);
            if (!stateInstance.isForCompensation()) {

                if (ExecutionStatus.SU.equals(stateInstance.getCompensationStatus())) {
                    continue;
                }

                if (StateType.SUB_STATE_MACHINE.equals(stateInstance.getType())) {

                    StateInstance finalState = stateInstance;

                    while (StringUtils.hasText(finalState.getStateIdRetriedFor())) {
                        finalState = stateMachineConfig
                                .getStateLogStore()
                                .getStateInstance(finalState.getStateIdRetriedFor(), finalState.getMachineInstanceId());
                    }

                    List<StateMachineInstance> subInst = stateMachineConfig
                            .getStateLogStore()
                            .queryStateMachineInstanceByParentId(EngineUtils.generateParentId(finalState));
                    if (CollectionUtils.isNotEmpty(subInst)) {
                        if (ExecutionStatus.SU.equals(subInst.get(0).getCompensationStatus())) {
                            continue;
                        }

                        if (ExecutionStatus.UN.equals(subInst.get(0).getCompensationStatus())) {
                            throw new ForwardInvalidException(
                                    "Last forward execution state instance is SubStateMachine and compensation status is "
                                            + "[UN], Operation[forward] denied, stateInstanceId:"
                                            + stateInstance.getId(),
                                    FrameworkErrorCode.OperationDenied);
                        }
                    }
                } else if (ExecutionStatus.UN.equals(stateInstance.getCompensationStatus())) {

                    throw new ForwardInvalidException(
                            "Last forward execution state instance compensation status is [UN], Operation[forward] "
                                    + "denied, stateInstanceId:"
                                    + stateInstance.getId(),
                            FrameworkErrorCode.OperationDenied);
                }

                lastForwardStateInstance = stateInstance;
                break;
            }
        }
        return lastForwardStateInstance;
    }

    @Override
    public StateMachineInstance compensate(String stateMachineInstId, Map<String, Object> replaceParams)
            throws EngineExecutionException {
        return compensateInternal(stateMachineInstId, replaceParams, false, null);
    }

    @Override
    public StateMachineInstance compensateAsync(
            String stateMachineInstId, Map<String, Object> replaceParams, AsyncCallback callback)
            throws EngineExecutionException {
        return compensateInternal(stateMachineInstId, replaceParams, true, callback);
    }

    public StateMachineInstance compensateInternal(
            String stateMachineInstId, Map<String, Object> replaceParams, boolean async, AsyncCallback callback)
            throws EngineExecutionException {

        StateMachineInstance stateMachineInstance = reloadStateMachineInstance(stateMachineInstId);

        if (stateMachineInstance == null) {
            throw new EngineExecutionException(
                    "StateMachineInstance is not exits", FrameworkErrorCode.StateMachineInstanceNotExists);
        }

        if (ExecutionStatus.SU.equals(stateMachineInstance.getCompensationStatus())) {
            return stateMachineInstance;
        }

        if (DomainConstants.STATE_MACHINE_TYPE_JAVA.equals(
                stateMachineInstance.getStateMachine().getType())) {
            if (stateMachineInstance.getStatus() == ExecutionStatus.WA
                    || stateMachineInstance.getStateList().stream()
                            .anyMatch(step -> unresolved(step)
                                    && stateMachineInstance.getStateMachine().getState(step.getName())
                                            instanceof PaymentState)) {
                throw new EngineExecutionException(
                        "Resolve the pending payment before compensation", FrameworkErrorCode.OperationDenied);
            }
            if (stateMachineInstance.isRunning()
                    && !EngineUtils.isTimeout(
                            stateMachineInstance.getGmtUpdated(), stateMachineConfig.getTransOperationTimeout())) {
                throw new EngineExecutionException(
                        "Cannot compensate a running Java Saga", FrameworkErrorCode.OperationDenied);
            }
        }

        if (stateMachineInstance.getCompensationStatus() != null) {
            ExecutionStatus[] denyStatus = new ExecutionStatus[] {ExecutionStatus.SU};
            checkStatus(
                    stateMachineInstance,
                    null,
                    denyStatus,
                    null,
                    stateMachineInstance.getCompensationStatus(),
                    "compensate");
        }

        checkJavaRequest(stateMachineInstance, replaceParams);
        if (replaceParams != null) {
            stateMachineInstance.getEndParams().putAll(replaceParams);
        }

        ProcessContextBuilder contextBuilder = ProcessContextBuilder.create()
                .withProcessType(ProcessType.STATE_LANG)
                .withOperationName(DomainConstants.OPERATION_NAME_COMPENSATE)
                .withAsyncCallback(callback)
                .withStateMachineInstance(stateMachineInstance)
                .withStateMachineConfig(getStateMachineConfig())
                .withStateMachineEngine(this);

        contextBuilder.withIsAsyncExecution(async);

        ProcessContext context = contextBuilder.build();

        Map<String, Object> contextVariables = getStateMachineContextVariables(stateMachineInstance);

        if (replaceParams != null) {
            contextVariables.putAll(replaceParams);
        }
        putBusinessKeyToContextVariables(stateMachineInstance, contextVariables);

        ConcurrentHashMap<String, Object> concurrentContextVariables = new ConcurrentHashMap<>(contextVariables.size());
        nullSafeCopy(contextVariables, concurrentContextVariables);

        context.setVariable(DomainConstants.VAR_NAME_STATEMACHINE_CONTEXT, concurrentContextVariables);
        stateMachineInstance.setContext(concurrentContextVariables);

        CompensationTriggerStateImpl tempCompensationTriggerState = new CompensationTriggerStateImpl();
        tempCompensationTriggerState.setStateMachine(stateMachineInstance.getStateMachine());

        stateMachineInstance.setRunning(true);

        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("Operation [compensate] start.  stateMachineInstance[id:" + stateMachineInstance.getId() + "]");
        }

        if (stateMachineInstance.getStateMachine().isPersist()) {
            stateMachineConfig.getStateLogStore().recordStateMachineRestarted(stateMachineInstance, context);
        }
        try {
            StateInstruction inst = new StateInstruction();
            inst.setTenantId(stateMachineInstance.getTenantId());
            inst.setStateMachineName(stateMachineInstance.getStateMachine().getName());
            inst.setTemporaryState(tempCompensationTriggerState);

            context.setInstruction(inst);

            if (async) {
                stateMachineConfig.getAsyncProcessCtrlEventPublisher().publish(context);
            } else {
                stateMachineConfig.getProcessCtrlEventPublisher().publish(context);
            }

        } catch (EngineExecutionException e) {
            LOGGER.error("Operation [compensate] failed", e);
            throw e;
        }

        return stateMachineInstance;
    }

    @Override
    public StateMachineInstance skipAndForward(String stateMachineInstId, Map<String, Object> replaceParams)
            throws EngineExecutionException {
        return forwardInternal(stateMachineInstId, replaceParams, false, true, null);
    }

    @Override
    public StateMachineInstance skipAndForwardAsync(String stateMachineInstId, AsyncCallback callback)
            throws EngineExecutionException {
        return forwardInternal(stateMachineInstId, null, false, true, callback);
    }

    /**
     * override state machine instance
     *
     * @param instId the state instance id
     * @return the state machine instance
     */
    @Override
    public StateMachineInstance reloadStateMachineInstance(String instId) {

        StateMachineInstance inst = stateMachineConfig.getStateLogStore().getStateMachineInstance(instId);
        if (inst != null) {
            StateMachine stateMachine = inst.getStateMachine();
            if (stateMachine == null) {
                stateMachine = stateMachineConfig.getStateMachineRepository().getStateMachineById(inst.getMachineId());
                inst.setStateMachine(stateMachine);
            }
            if (stateMachine == null) {
                throw new EngineExecutionException(
                        "StateMachine[id:" + inst.getMachineId() + "] not exist.", FrameworkErrorCode.ObjectNotExists);
            }

            List<StateInstance> stateList = inst.getStateList();
            if (CollectionUtils.isEmpty(stateList)) {
                stateList = stateMachineConfig.getStateLogStore().queryStateInstanceListByMachineInstanceId(instId);
                if (CollectionUtils.isNotEmpty(stateList)) {
                    for (StateInstance tmpStateInstance : stateList) {
                        inst.putStateInstance(tmpStateInstance.getId(), tmpStateInstance);
                    }
                }
            }

            if (DomainConstants.STATE_MACHINE_TYPE_JAVA.equals(stateMachine.getType())
                    && inst.getStateList().size() > 1) {
                orderJavaSteps(stateMachine, inst.getStateList());
            }
            if (CollectionUtils.isEmpty(inst.getEndParams())) {
                inst.setEndParams(replayContextVariables(inst));
            }
        }
        return inst;
    }

    // Every edge points to a later call site, including unrolled iterations. The next worker's
    // clock can run behind the one that suspended the payment. Prefer graph order to wall time.
    private static void orderJavaSteps(StateMachine machine, List<StateInstance> history) {
        Map<String, Integer> positions = new HashMap<>();
        for (String name : machine.getStates().keySet()) {
            positions.put(name, positions.size());
        }
        history.sort(Comparator.comparingInt((StateInstance step) -> {
                    int position = positions.getOrDefault(step.getName(), positions.size());
                    return step.isForCompensation() ? Integer.MAX_VALUE - position : position;
                })
                .thenComparing(step -> !step.isIgnoreStatus())
                .thenComparing(StateInstance::getGmtStarted));
    }

    /**
     * Check if the status is legal
     *
     * @param stateMachineInstance the state machine instance
     * @param acceptStatus accept status
     * @param denyStatus deny status
     * @param status execution status
     * @param compenStatus compensate status
     * @param operation the operation
     * @return the boolean
     */
    protected boolean checkStatus(
            StateMachineInstance stateMachineInstance,
            ExecutionStatus[] acceptStatus,
            ExecutionStatus[] denyStatus,
            ExecutionStatus status,
            ExecutionStatus compenStatus,
            String operation) {
        if (status != null && compenStatus != null) {
            throw new EngineExecutionException(
                    "status and compensationStatus are not supported at the same time",
                    FrameworkErrorCode.InvalidParameter);
        }
        if (status == null && compenStatus == null) {
            throw new EngineExecutionException(
                    "status and compensationStatus must input at least one", FrameworkErrorCode.InvalidParameter);
        }
        if (ExecutionStatus.SU.equals(compenStatus)) {
            String message =
                    buildExceptionMessage(stateMachineInstance, null, null, null, ExecutionStatus.SU, operation);
            throw new EngineExecutionException(message, FrameworkErrorCode.OperationDenied);
        }

        if (stateMachineInstance.isRunning()
                && !EngineUtils.isTimeout(
                        stateMachineInstance.getGmtUpdated(), stateMachineConfig.getTransOperationTimeout())) {
            throw new EngineExecutionException(
                    "StateMachineInstance [id:" + stateMachineInstance.getId() + "] is running, operation[" + operation
                            + "] denied",
                    FrameworkErrorCode.OperationDenied);
        }

        if ((denyStatus == null || denyStatus.length == 0) && (acceptStatus == null || acceptStatus.length == 0)) {
            throw new EngineExecutionException(
                    "StateMachineInstance[id:" + stateMachineInstance.getId()
                            + "], acceptable status and deny status must input at least one",
                    FrameworkErrorCode.InvalidParameter);
        }

        ExecutionStatus currentStatus = (status != null) ? status : compenStatus;

        if (!(denyStatus == null || denyStatus.length == 0)) {
            for (ExecutionStatus tempDenyStatus : denyStatus) {
                if (tempDenyStatus.compareTo(currentStatus) == 0) {
                    String message = buildExceptionMessage(
                            stateMachineInstance, acceptStatus, denyStatus, status, compenStatus, operation);
                    throw new EngineExecutionException(message, FrameworkErrorCode.OperationDenied);
                }
            }
        }

        if (acceptStatus == null || acceptStatus.length == 0) {
            return true;
        } else {
            for (ExecutionStatus tempStatus : acceptStatus) {
                if (tempStatus.compareTo(currentStatus) == 0) {
                    return true;
                }
            }
        }

        String message =
                buildExceptionMessage(stateMachineInstance, acceptStatus, denyStatus, status, compenStatus, operation);
        throw new EngineExecutionException(message, FrameworkErrorCode.OperationDenied);
    }

    private String buildExceptionMessage(
            StateMachineInstance stateMachineInstance,
            ExecutionStatus[] acceptStatus,
            ExecutionStatus[] denyStatus,
            ExecutionStatus status,
            ExecutionStatus compenStatus,
            String operation) {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder
                .append("StateMachineInstance[id:")
                .append(stateMachineInstance.getId())
                .append("]");
        if (acceptStatus != null) {
            stringBuilder.append(",acceptable status :");
            for (ExecutionStatus tempStatus : acceptStatus) {
                stringBuilder.append(tempStatus.toString());
                stringBuilder.append(" ");
            }
        }
        if (denyStatus != null) {
            stringBuilder.append(",deny status:");
            for (ExecutionStatus tempStatus : denyStatus) {
                stringBuilder.append(tempStatus.toString());
                stringBuilder.append(" ");
            }
        }
        if (status != null) {
            stringBuilder.append(",current status:");
            stringBuilder.append(status.toString());
        }
        if (compenStatus != null) {
            stringBuilder.append(",current compensation status:");
            stringBuilder.append(compenStatus.toString());
        }
        stringBuilder.append(",so operation [").append(operation).append("] denied");
        return stringBuilder.toString();
    }

    private void putBusinessKeyToContextVariables(
            StateMachineInstance stateMachineInstance, Map<String, Object> contextVariables) {
        if (StringUtils.hasText(stateMachineInstance.getBusinessKey())
                && !contextVariables.containsKey(DomainConstants.VAR_NAME_BUSINESSKEY)) {
            contextVariables.put(DomainConstants.VAR_NAME_BUSINESSKEY, stateMachineInstance.getBusinessKey());
        }
    }

    @Override
    public StateMachineConfig getStateMachineConfig() {
        return stateMachineConfig;
    }

    public void setStateMachineConfig(StateMachineConfig stateMachineConfig) {
        this.stateMachineConfig = stateMachineConfig;
    }
}
