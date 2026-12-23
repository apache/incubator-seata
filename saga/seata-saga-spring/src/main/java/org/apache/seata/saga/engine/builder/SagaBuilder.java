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

import org.apache.seata.common.util.StringUtils;
import org.apache.seata.saga.engine.StateMachineConfig;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.pcext.BooleanChoiceState;
import org.apache.seata.saga.engine.pcext.PaymentState;
import org.apache.seata.saga.engine.pcext.utils.LoopTaskUtils;
import org.apache.seata.saga.engine.store.PaymentLogStore;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.impl.AbstractTaskState.ExceptionMatchImpl;
import org.apache.seata.saga.statelang.domain.impl.AbstractTaskState.RetryImpl;
import org.apache.seata.saga.statelang.domain.impl.BaseState;
import org.apache.seata.saga.statelang.domain.impl.CompensationTriggerStateImpl;
import org.apache.seata.saga.statelang.domain.impl.FailEndStateImpl;
import org.apache.seata.saga.statelang.domain.impl.StateMachineImpl;
import org.apache.seata.saga.statelang.domain.impl.SucceedEndStateImpl;
import org.apache.seata.saga.statelang.validator.StateMachineValidator;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/** Builds a forward-only state machine with optional boolean branches. Configure this builder once during application startup. */
public final class SagaBuilder<T> {
    /** Terminal targets for explicit branches. */
    public static final String SUCCESS = "~success";

    public static final String ROLLBACK = "~rollback";
    private static final String FAILURE = "~failure";
    private static final String UNDO = "~undo~";

    private final StateMachineEngine engine;
    private final String name;
    private final Class<T> requestType;
    private final Map<String, Step<T>> steps = new LinkedHashMap<>();
    private Step<T> current;
    private String version;

    SagaBuilder(StateMachineEngine engine, String name, Class<T> requestType) {
        this.engine = engine;
        this.name = identifier(name, "name");
        this.requestType = Objects.requireNonNull(requestType, "requestType");
        if (requestType.isPrimitive()) {
            throw new IllegalArgumentException("Use a boxed Saga request type");
        }
    }

    /** Change this version when the workflow or its action contracts change. */
    public SagaBuilder<T> version(String version) {
        this.version = identifier(version, "version");
        return this;
    }

    public SagaBuilder<T> step(String id) {
        if (StringUtils.isBlank(id)
                || id.startsWith("~")
                || id.contains(LoopTaskUtils.LOOP_STATE_NAME_PATTERN)
                || id.length() > 128 - UNDO.length()) {
            throw new IllegalArgumentException("Invalid Saga step ID: " + id);
        }
        if (steps.containsKey(id)) {
            throw new IllegalArgumentException("Duplicate Saga step: " + id);
        }
        current = new Step<>();
        steps.put(id, current);
        return this;
    }

    /** For methods with no return value. Java discards any value passed to a void method reference. */
    public SagaBuilder<T> actionVoid(SagaVoidAction<? super T> action) {
        Objects.requireNonNull(action, "action");
        return setAction((id, service, type) -> new AbstractJavaActionState.VoidAction<>(id, service, type, action));
    }

    /** Keep the original result. Advance only when the supplied condition accepts it. */
    public <R> SagaBuilder<T> action(SagaAction<? super T, R> action, Predicate<? super R> success) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(success, "success");
        return setAction((id, service, type) ->
                new AbstractJavaActionState.ReturningAction<>(id, service, type, action, success));
    }

    /**
     * Classify a normal return, including null, once per invocation. Only use
     * {@link Outcome#REJECTED_AND_COMPENSATE} when the action definitely had no effect.
     * A missing decision or a classifier error stops the current execution as unknown.
     */
    public <R> SagaBuilder<T> actionWithOutcome(
            SagaAction<? super T, R> action, Function<? super R, Outcome> classify) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(classify, "classify");
        return setAction((id, service, type) ->
                new AbstractJavaActionState.ReturningAction<>(id, service, type, action, classify, ROLLBACK));
    }

    /**
     * Route a confirmed boolean result to a later step, SUCCESS or ROLLBACK.
     * False must mean that the action did not apply its update. Null remains unconfirmed.
     */
    public SagaBuilder<T> branch(SagaAction<? super T, Boolean> action, String whenTrue, String whenFalse) {
        Objects.requireNonNull(action, "action");
        checkTarget(whenTrue);
        checkTarget(whenFalse);
        if (current().next != null) {
            throw new IllegalStateException("Step already has a next state");
        }
        setAction((id, service, type) -> new AbstractJavaActionState.BooleanAction<>(id, service, type, action));
        current.next = whenTrue;
        current.whenFalse = whenFalse;
        return this;
    }

    /**
     * Run a debit once. Null or an exception requires reconciliation. A missing decline path
     * stops at a failure end, so even a bare return cannot acknowledge a declined order.
     */
    public SagaBuilder<T> payment(SagaAction<? super T, Boolean> action, String whenPaid, String whenDeclined) {
        Objects.requireNonNull(action, "action");
        checkTarget(whenPaid);
        if (whenDeclined != null) {
            checkTarget(whenDeclined);
        }
        if (current().next != null) {
            throw new IllegalStateException("Step already has a next state");
        }
        setAction((id, service, type) -> new AbstractJavaActionState.PaymentAction<>(id, service, type, action));
        current.next = whenPaid;
        current.whenFalse = whenDeclined == null ? FAILURE : whenDeclined;
        return this;
    }

    /** Wait for an external payment. A confirmed decline compensates previous steps. */
    public SagaBuilder<T> awaitPayment() {
        return setAction((id, service, type) -> new AbstractJavaActionState.PaymentAction<>(id, service, type, null));
    }

    /** Override sequential fall-through, for example to end one arm of a branch. */
    public SagaBuilder<T> next(String target) {
        checkTarget(target);
        if (current().next != null) {
            throw new IllegalStateException("Step already has a next state");
        }
        current.next = target;
        return this;
    }

    private void checkTarget(String target) {
        if (StringUtils.isBlank(target)
                || steps.containsKey(target)
                || (target.startsWith("~") && !SUCCESS.equals(target) && !ROLLBACK.equals(target))) {
            throw new IllegalArgumentException("Expected a later step or a terminal target: " + target);
        }
    }

    /** Control replay of the current action on forward recovery, independently of in-process retry. */
    public SagaBuilder<T> allowForwardRetry(boolean allowed) {
        current().forwardRetryAllowed = allowed;
        return this;
    }

    /** For compensation methods with no return value. */
    public SagaBuilder<T> compensateVoid(SagaVoidAction<? super T> compensation) {
        Objects.requireNonNull(compensation, "compensation");
        return setCompensation(
                (id, service, type) -> new AbstractJavaActionState.VoidAction<>(id, service, type, compensation));
    }

    /** Mark compensation successful only when the supplied condition accepts its result. */
    public <R> SagaBuilder<T> compensate(SagaAction<? super T, R> compensation, Predicate<? super R> success) {
        Objects.requireNonNull(compensation, "compensation");
        Objects.requireNonNull(success, "success");
        return setCompensation((id, service, type) ->
                new AbstractJavaActionState.ReturningAction<>(id, service, type, compensation, success));
    }

    private SagaBuilder<T> setAction(TaskFactory<T> action) {
        if (current().action != null) {
            throw new IllegalStateException("Step already has an action");
        }
        current.action = action;
        return this;
    }

    private SagaBuilder<T> setCompensation(TaskFactory<T> compensation) {
        if (current().compensation != null) {
            throw new IllegalStateException("Step already has a compensation");
        }
        current.compensation = compensation;
        return this;
    }

    public SagaBuilder<T> retry(Class<? extends Exception> exception, int maxRetries) {
        return retry(exception, maxRetries, Duration.ZERO);
    }

    /** Retry the current action up to maxRetries times in addition to the first attempt. */
    public SagaBuilder<T> retry(Class<? extends Exception> exception, int maxRetries, Duration interval) {
        if (maxRetries < 1 || interval.isNegative()) {
            throw new IllegalArgumentException("Retry count must be positive and interval non-negative");
        }
        if (current().retry != null) {
            throw new IllegalStateException("Step already has a retry policy");
        }
        RetryImpl retry = new RetryImpl();
        retry.setExceptions(Collections.singletonList(exception.getName()));
        retry.setExceptionClasses(Collections.singletonList(exception));
        retry.setMaxAttempts(maxRetries);
        retry.setIntervalSeconds(interval.toMillis() / 1000.0);
        retry.setBackoffRate(1);
        current.retry = retry;
        return this;
    }

    /** The action failed without applying an update. Compensate earlier steps in reverse order. */
    public SagaBuilder<T> rollbackOn(Class<? extends Exception> exception) {
        if (current().rollback != null) {
            throw new IllegalStateException("Step already has a rollback policy");
        }
        current.rollback = Objects.requireNonNull(exception, "exception");
        return this;
    }

    /** Validate and register the graph without invoking any business actions. */
    public Saga<T> build() {
        if (version == null || steps.isEmpty()) {
            throw new IllegalStateException("A Saga requires a version and at least one step");
        }
        StateMachineConfig config = engine.getStateMachineConfig();
        StateMachineImpl machine = new StateMachineImpl();
        // Routing looks up the machine by name and tenant even when recovering by ID.
        machine.setName("java:" + name + "@" + version);
        if (machine.getName().length() > 128) {
            throw new IllegalArgumentException("Versioned Saga name exceeds the service_name column length (128)");
        }
        machine.setVersion(version);
        machine.setTenantId(config.getDefaultTenantId());
        String identity = machine.getTenantId() + "\0" + machine.getName();
        machine.setId(UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8))
                .toString()
                .replace("-", ""));
        machine.setType(DomainConstants.STATE_MACHINE_TYPE_JAVA);
        machine.setPersist(config.getStateLogStore() != null);
        machine.setStartState(steps.keySet().iterator().next());

        AbstractJavaActionState<T> previous = null;
        for (Map.Entry<String, Step<T>> entry : steps.entrySet()) {
            String id = entry.getKey();
            Step<T> step = entry.getValue();
            if (step.action == null) {
                throw new IllegalStateException("Missing action for step " + id);
            }
            AbstractJavaActionState<T> task = step.action.create(id, machine.getName(), requestType);
            if (task instanceof PaymentState) {
                if (((PaymentState) task).isWait() && !(config.getStateLogStore() instanceof PaymentLogStore)) {
                    throw new IllegalStateException("awaitPayment requires a durable callback-capable database log");
                }
                if (step.retry != null || step.rollback != null) {
                    throw new IllegalStateException("Payment exceptions require reconciliation, not retry or rollback");
                }
                task.setForwardRetryAllowed(false);
            } else {
                task.setForwardRetryAllowed(step.forwardRetryAllowed);
            }
            machine.putState(id, task);
            if (previous != null && previous.getNext() == null) {
                previous.setNext(id);
            }
            previous = task;
            if (step.whenFalse != null) {
                String choiceName = "~if~" + id;
                task.setNext(choiceName);
                addState(machine, choiceName, new BooleanChoiceState(id, step.next, step.whenFalse));
            } else if (step.next != null) {
                task.setNext(step.next);
            }
            if (step.compensation != null) {
                AbstractJavaActionState<T> undo = step.compensation.create(UNDO + id, machine.getName(), requestType);
                undo.setForCompensation(true);
                task.setCompensateState(undo.getName());
                machine.putState(undo.getName(), undo);
            }
            if (step.retry != null) {
                task.setRetry(Collections.singletonList(step.retry));
            }
            if (step.rollback != null) {
                routeRejection(task, step.rollback);
            }
            if (step.rollback != null
                    || ROLLBACK.equals(task.getRejectionRoute())
                    || ROLLBACK.equals(step.next)
                    || FAILURE.equals(step.whenFalse)
                    || ROLLBACK.equals(step.whenFalse)) {
                addRollbackPath(machine);
            }
        }
        if (previous.getNext() == null) {
            previous.setNext(SUCCESS);
        }
        addState(machine, SUCCESS, new SucceedEndStateImpl());
        validatePaymentPaths(machine);
        new StateMachineValidator().validate(machine);
        config.getStateMachineRepository().registerLocalStateMachine(machine);
        return new Saga<>(engine, machine);
    }

    // Targets always point forward. In reverse order, track every route that can reach
    // success without another payment. A common tail such as an audit cannot settle a decline.
    private void validatePaymentPaths(StateMachineImpl machine) {
        List<String> names = new ArrayList<>(steps.keySet());
        Set<String> unpaidSuccess = new HashSet<>();
        unpaidSuccess.add(SUCCESS);
        String following = SUCCESS;
        for (int i = names.size() - 1; i >= 0; i--) {
            String name = names.get(i);
            Step<T> step = steps.get(name);
            if (machine.getState(name) instanceof PaymentState) {
                if (unpaidSuccess.contains(step.whenFalse)) {
                    throw new IllegalArgumentException("A declined payment at " + name
                            + " cannot reach success without another payment or awaitPayment");
                }
            } else if (unpaidSuccess.contains(step.next == null ? following : step.next)
                    || unpaidSuccess.contains(step.whenFalse)) {
                unpaidSuccess.add(name);
            }
            following = name;
        }
    }

    private static void routeRejection(AbstractJavaActionState<?> task, Class<? extends Exception> failure) {
        ExceptionMatchImpl match = new ExceptionMatchImpl();
        match.setExceptions(Collections.singletonList(failure.getName()));
        match.setExceptionClasses(Collections.singletonList(failure));
        match.setNext(ROLLBACK);
        task.setCatches(Collections.singletonList(match));

        // An unknown update (UN) is itself eligible for compensation. A known rejection (FA) is not.
        task.setStatus(Collections.singletonMap("$Exception{" + failure.getName() + "}", ExecutionStatus.FA.name()));
    }

    private static void addRollbackPath(StateMachineImpl machine) {
        if (machine.getState(ROLLBACK) == null) {
            CompensationTriggerStateImpl trigger = new CompensationTriggerStateImpl();
            trigger.setNext(FAILURE);
            addState(machine, ROLLBACK, trigger);
            FailEndStateImpl end = new FailEndStateImpl();
            end.setErrorCode("SAGA_REJECTED");
            end.setMessage("Saga action rejected");
            addState(machine, FAILURE, end);
        }
    }

    private static void addState(StateMachineImpl machine, String name, BaseState state) {
        state.setName(name);
        machine.putState(name, state);
    }

    private Step<T> current() {
        if (current == null) {
            throw new IllegalStateException("Call step before configuring an action");
        }
        return current;
    }

    private static String identifier(String value, String field) {
        if (StringUtils.isBlank(value) || value.contains("@") || value.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid Saga " + field + ": " + value);
        }
        return value;
    }

    @FunctionalInterface
    private interface TaskFactory<T> {
        AbstractJavaActionState<T> create(String name, String service, Class<T> type);
    }

    private static final class Step<T> {
        // Existing Builder definitions opt into recovery by calling forward. Annotation users
        // explicitly declare whether their service is safe to invoke again.
        private boolean forwardRetryAllowed = true;
        private String next;
        private String whenFalse;
        private TaskFactory<T> action;
        private TaskFactory<T> compensation;
        private RetryImpl retry;
        private Class<? extends Exception> rollback;
    }
}
