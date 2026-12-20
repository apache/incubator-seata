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

import org.apache.seata.saga.statelang.domain.ExecutionStatus;

/** How the workflow should handle a normal return. The original value remains the step output. */
public enum Outcome {
    /** The action completed successfully. Continue to the next step. */
    SUCCEEDED(ExecutionStatus.SU),
    /** The action definitely had no effect. Compensate earlier steps in reverse order. */
    REJECTED_AND_COMPENSATE(ExecutionStatus.FA),
    /** Stop this execution without starting compensation. Recovery may still be requested later. */
    UNKNOWN(ExecutionStatus.UN);

    final ExecutionStatus status;

    Outcome(ExecutionStatus status) {
        this.status = status;
    }
}
