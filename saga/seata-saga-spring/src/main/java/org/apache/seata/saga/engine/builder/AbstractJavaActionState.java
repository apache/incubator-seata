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

import org.apache.seata.common.json.JsonUtil;
import org.apache.seata.saga.engine.invoker.impl.SpringBeanServiceInvoker;
import org.apache.seata.saga.engine.pcext.PaymentState;
import org.apache.seata.saga.engine.pcext.ServiceTaskResultMatcher;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.impl.ServiceTaskStateImpl;

import java.util.Collections;
import java.util.function.Function;
import java.util.function.Predicate;

/** The application rebinds method references when it rebuilds the graph at startup. */
abstract class AbstractJavaActionState<T> extends ServiceTaskStateImpl implements ServiceTaskResultMatcher {

    private final Class<T> requestType;
    private boolean forwardRetryAllowed;

    void setForwardRetryAllowed(boolean allowed) {
        forwardRetryAllowed = allowed;
    }

    @Override
    public boolean isForwardRetryAllowed() {
        return forwardRetryAllowed;
    }

    private AbstractJavaActionState(String name, String service, Class<T> requestType) {
        this.requestType = requestType;
        setName(name);
        setServiceName(service);
        setServiceMethod(name);
        setServiceType(DomainConstants.SERVICE_TYPE_JAVA_ACTION);
        setInput(Collections.singletonList("$.[" + Saga.REQUEST + "]"));
    }

    abstract Object execute(T request) throws Exception;

    static final class VoidAction<T> extends AbstractJavaActionState<T> {
        private final SagaVoidAction<? super T> action;

        VoidAction(String name, String service, Class<T> type, SagaVoidAction<? super T> action) {
            super(name, service, type);
            this.action = action;
        }

        @Override
        Object execute(T request) throws Exception {
            action.execute(request);
            return null;
        }

        @Override
        public boolean isSuccessful(Object output) {
            return output == null;
        }
    }

    static class BooleanAction<T> extends AbstractJavaActionState<T> {
        private final SagaAction<? super T, Boolean> condition;

        BooleanAction(String name, String service, Class<T> type, SagaAction<? super T, Boolean> condition) {
            super(name, service, type);
            this.condition = condition;
        }

        @Override
        Boolean execute(T request) throws Exception {
            return condition.execute(request);
        }

        @Override
        public boolean isSuccessful(Object output) {
            return Boolean.TRUE.equals(output);
        }

        @Override
        public ExecutionStatus match(Object output) {
            if (!(output instanceof Boolean)) {
                return ExecutionStatus.UN;
            }
            return (Boolean) output ? ExecutionStatus.SU : ExecutionStatus.FA;
        }

        @Override
        public String getRejectionRoute() {
            // Both results go to the same Choice. FA excludes this action from compensation.
            return getNext();
        }
    }

    static final class PaymentAction<T> extends BooleanAction<T> implements PaymentState {
        private final boolean wait;

        PaymentAction(String name, String service, Class<T> type, SagaAction<? super T, Boolean> action) {
            super(name, service, type, action == null ? request -> null : action);
            wait = action == null;
        }

        @Override
        public boolean isWait() {
            return wait;
        }

        @Override
        public ExecutionStatus match(Object output) {
            return wait ? ExecutionStatus.WA : super.match(output);
        }

        @Override
        public String getRejectionRoute() {
            return wait ? SagaBuilder.ROLLBACK : super.getRejectionRoute();
        }
    }

    static final class ReturningAction<T, R> extends AbstractJavaActionState<T> {
        private final SagaAction<? super T, R> action;
        private final Function<? super R, Outcome> classify;
        private final String rejectionRoute;

        ReturningAction(
                String name,
                String service,
                Class<T> type,
                SagaAction<? super T, R> action,
                Predicate<? super R> success) {
            this(name, service, type, action, value -> success.test(value) ? Outcome.SUCCEEDED : Outcome.UNKNOWN, null);
        }

        ReturningAction(
                String name,
                String service,
                Class<T> type,
                SagaAction<? super T, R> action,
                Function<? super R, Outcome> classify,
                String rejectionRoute) {
            super(name, service, type);
            this.action = action;
            this.classify = classify;
            this.rejectionRoute = rejectionRoute;
        }

        @Override
        R execute(T request) throws Exception {
            return action.execute(request);
        }

        @Override
        public boolean isSuccessful(Object output) {
            return match(output) == ExecutionStatus.SU;
        }

        @Override
        @SuppressWarnings("unchecked")
        public ExecutionStatus match(Object output) {
            // The engine supplies this invocation's original result before serialization.
            Outcome outcome = classify.apply((R) output);
            return outcome == null ? ExecutionStatus.UN : outcome.status;
        }

        @Override
        public String getRejectionRoute() {
            return rejectionRoute;
        }
    }

    private Object invoke(Object request) throws Exception {
        return execute(requestType.cast(request));
    }

    static final class Invoker extends SpringBeanServiceInvoker {
        @Override
        protected Object doInvoke(ServiceTaskStateImpl state, Object[] input) throws Throwable {
            if (!(state instanceof AbstractJavaActionState) || input.length != 1 || input[0] == null) {
                throw new IllegalArgumentException(
                        "Expected a bound Java action and one request for " + state.getName());
            }
            AbstractJavaActionState<?> task = (AbstractJavaActionState<?>) state;
            // Only the application-provided type is used to read a persisted input snapshot.
            Object request = state.getStateMachine().isPersist()
                    ? JsonUtil.parseObject((String) input[0], task.requestType, true)
                    : input[0];
            return invokeWithRetry(task, () -> task.invoke(request));
        }
    }
}
