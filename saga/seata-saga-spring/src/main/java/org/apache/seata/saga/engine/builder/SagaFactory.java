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

import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.invoker.ServiceInvoker;
import org.apache.seata.saga.statelang.domain.DomainConstants;

import java.util.Objects;

/** Creates Java-defined Sagas for an initialized Spring state machine engine. */
public final class SagaFactory {
    private final StateMachineEngine engine;

    public SagaFactory(StateMachineEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
        ServiceInvoker previous = engine.getStateMachineConfig()
                .getServiceInvokerManager()
                .getServiceInvokerMap()
                .putIfAbsent(DomainConstants.SERVICE_TYPE_JAVA_ACTION, new AbstractJavaActionState.Invoker());
        if (previous != null && !(previous instanceof AbstractJavaActionState.Invoker)) {
            throw new IllegalStateException(
                    "Service type already registered: " + DomainConstants.SERVICE_TYPE_JAVA_ACTION);
        }
    }

    /** Whether this engine records instances for lookup by business key. */
    public boolean isPersistent() {
        return engine.getStateMachineConfig().getStateLogStore() != null;
    }

    public <T> SagaBuilder<T> create(String name, Class<T> requestType) {
        return new SagaBuilder<>(engine, name, requestType);
    }
}
