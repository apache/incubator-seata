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

import org.apache.seata.saga.statelang.domain.StateMachineInstance;

/** A void orchestration method must not return normally after rejection, compensation or an unknown result. */
public final class SagaExecutionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient StateMachineInstance instance;

    SagaExecutionException(StateMachineInstance instance) {
        super(
                "Saga " + instance.getId() + " did not succeed. Status=" + instance.getStatus() + ", compensation="
                        + instance.getCompensationStatus(),
                instance.getException());
        this.instance = instance;
    }

    public StateMachineInstance getInstance() {
        return instance;
    }
}
