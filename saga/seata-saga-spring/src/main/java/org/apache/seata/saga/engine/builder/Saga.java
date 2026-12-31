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
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.StateMachine;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** A reusable handle to one version of a Saga. Each execution has its own instance and context. */
public final class Saga<T> {
    static final String REQUEST = DomainConstants.VAR_NAME_JAVA_REQUEST;

    private final StateMachineEngine engine;
    private final String name;
    private final String tenantId;
    private final boolean persist;

    Saga(StateMachineEngine engine, StateMachine definition) {
        this.engine = engine;
        this.name = definition.getName();
        this.tenantId = definition.getTenantId();
        this.persist = definition.isPersist();
    }

    public StateMachineInstance execute(T request) {
        return engine.start(name, tenantId, parameters(request));
    }

    public StateMachineInstance execute(String businessKey, T request) {
        return engine.startWithBusinessKey(name, tenantId, businessKey, parameters(request));
    }

    private Map<String, Object> parameters(T request) {
        Map<String, Object> params = new HashMap<>();
        Objects.requireNonNull(request, "request");
        // The log stores a data-only snapshot, never a polymorphic application type.
        params.put(REQUEST, persist ? JsonUtil.toJSONString(request, true, false) : request);
        return params;
    }
}
