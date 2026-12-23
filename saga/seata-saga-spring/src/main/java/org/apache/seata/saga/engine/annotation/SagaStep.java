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

import org.apache.seata.saga.engine.builder.Outcome;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** An action in a {@link Saga} method. Calls outside that method retain their ordinary Java semantics. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface SagaStep {
    /** Public method on the same service accepting the same request. */
    String compensate() default "";

    /**
     * Allow forward recovery to invoke this step again with the original request when the outcome
     * is uncertain. The service must enforce idempotency across crashes and concurrent calls.
     */
    boolean idempotent() default false;

    /**
     * Fallback for a discarded result or a simple guard that only returns early.
     * For a confirmed negative result, prefer an explicit branch in the orchestration method.
     * Do not combine a service-level rollback with a different alternative in the workflow.
     */
    Outcome onFalse() default Outcome.UNKNOWN;
}
