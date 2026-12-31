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

import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.pcext.PaymentState;
import org.apache.seata.saga.engine.pcext.utils.EngineUtils;
import org.apache.seata.saga.engine.store.PaymentLogStore;
import org.apache.seata.saga.engine.store.StateLogStore;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.State;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;

import java.util.List;
import java.util.Objects;

/**
 * Control statements recognized when compiling an {@link Saga} method.
 * They must never silently succeed if a caller bypasses the Spring proxy.
 */
public final class SagaFlow {
    private SagaFlow() {}

    /** Suspend until a new payment attempt succeeds or is definitively declined. */
    public static void awaitPayment() {
        throw new IllegalStateException(
                "SagaFlow.awaitPayment() requires a compiled @Saga method invoked through Spring");
    }

    /**
     * Apply a verified gateway result to exactly one waiting or unconfirmed payment.
     * The caller must authenticate the notification and correlate the order and payment attempt.
     * A duplicate cannot re-execute the continuation or resolve a later attempt.
     */
    public static StateMachineInstance resumePayment(
            StateMachineEngine engine, String instanceId, String stepId, PaymentResult result) {
        Objects.requireNonNull(result, "result");
        StateLogStore store = engine.getStateMachineConfig().getStateLogStore();
        if (!(store instanceof PaymentLogStore)) {
            throw new IllegalStateException("Payment callbacks require a durable payment log");
        }
        StateMachineInstance instance = engine.reloadStateMachineInstance(instanceId);
        StateInstance attempt = instance == null || stepId == null
                ? null
                : instance.getStateMap().get(stepId);
        State state = attempt == null ? null : instance.getStateMachine().getState(attempt.getName());
        if (!(state instanceof PaymentState) || attempt.isForCompensation()) {
            throw new IllegalArgumentException("No such payment attempt: " + stepId);
        }
        if (result == PaymentResult.UNKNOWN) {
            return instance;
        }
        boolean paid = result.isPaid();
        List<StateInstance> history = instance.getStateList();
        if (attempt.getStatus() == ExecutionStatus.SU || attempt.getStatus() == ExecutionStatus.FA) {
            checkDuplicate(instance, stepId, paid);
            // A notifier can die on either side of the restart claim. Never take over a
            // live claim or use an old payment notification to retry a later step.
            if (attempt == history.get(history.size() - 1)
                    && instance.getCompensationStatus() == null
                    && canResumeConfirmedStep(engine, instance)) {
                return engine.forwardFrom(instanceId, stepId);
            }
            return instance;
        }
        ExecutionStatus expected = ((PaymentState) state).isWait() ? ExecutionStatus.WA : ExecutionStatus.UN;
        boolean interrupted = attempt.getStatus() == ExecutionStatus.RU
                && instance.isRunning()
                && EngineUtils.isTimeout(
                        attempt.getGmtStarted(), engine.getStateMachineConfig().getServiceInvokeTimeout());
        if ((attempt.getStatus() != expected && !interrupted)
                || attempt != history.get(history.size() - 1)
                || attempt.getOutputParams() != null
                || instance.getCompensationStatus() != null
                || instance.getStatus() == ExecutionStatus.SU
                || (instance.isRunning()
                        && !EngineUtils.isTimeout(
                                instance.getGmtUpdated(),
                                engine.getStateMachineConfig().getTransOperationTimeout()))) {
            throw new IllegalArgumentException("Payment is not pending: " + stepId);
        }

        // Persist the outcome before dispatch. If this process stops here, ordinary forward
        // recovery sees a confirmed step and resumes without another payment notification.
        if (!((PaymentLogStore) store).confirmPayment(attempt, paid)) {
            return checkDuplicate(engine.reloadStateMachineInstance(instanceId), stepId, paid);
        }
        return engine.forwardFrom(instanceId, stepId);
    }

    private static boolean canResumeConfirmedStep(StateMachineEngine engine, StateMachineInstance instance) {
        if (instance.isRunning()) {
            return instance.getStatus() == ExecutionStatus.RU
                    && EngineUtils.isTimeout(
                            instance.getGmtUpdated(),
                            engine.getStateMachineConfig().getTransOperationTimeout());
        }
        return instance.getStatus() == ExecutionStatus.WA || instance.getStatus() == ExecutionStatus.UN;
    }

    private static StateMachineInstance checkDuplicate(StateMachineInstance instance, String stepId, boolean paid) {
        StateInstance step = instance.getStateMap().get(stepId);
        if (step == null
                || step.getStatus() != (paid ? ExecutionStatus.SU : ExecutionStatus.FA)
                || step.getException() != null
                || !Boolean.valueOf(paid).equals(step.getOutputParams())) {
            throw new IllegalArgumentException("Conflicting payment result: " + stepId);
        }
        return instance;
    }

    /** End the forward path and compensate completed updates in reverse order. */
    public static void rollback() {
        throw new IllegalStateException("SagaFlow.rollback() requires a compiled @Saga method invoked through Spring");
    }
}
