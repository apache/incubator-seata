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
package org.apache.seata.saga.engine.pcext;

import org.apache.seata.saga.statelang.domain.ExecutionStatus;

/**
 * An optional condition on a service task's normal return. An unmatched result stops execution
 * with unknown status. Exceptions from the service still use the task's exception rules.
 */
@FunctionalInterface
public interface ServiceTaskResultMatcher {
    boolean isSuccessful(Object output);

    /** Evaluate the original output once, outside the action's exception and retry handling. */
    default ExecutionStatus match(Object output) {
        return isSuccessful(output) ? ExecutionStatus.SU : ExecutionStatus.UN;
    }

    /** Whether forward recovery can repeat an invocation that has no confirmed outcome. */
    default boolean isForwardRetryAllowed() {
        return true;
    }

    /** The target for a confirmed rejection (FA). A success predicate alone cannot establish rejection. */
    default String getRejectionRoute() {
        return null;
    }
}
