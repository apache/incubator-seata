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

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A synchronous workflow of annotated service calls with short-circuit conditions, shared
 * continuations and bounded loops. Declare this on a public void method accepting one request
 * and invoke it through the Spring bean.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Saga {
    String name();

    String version();

    /** Persist the String request as the tenant's unique business key before the first action. */
    boolean requestAsBusinessKey() default false;

    /**
     * Limit visits to each loop header, including calls that evaluate its condition. A final
     * local counter comparison that exits the loop does not consume a visit. Exceeding the
     * limit stops execution as unconfirmed before another service call. Zero permits only
     * loops whose termination can be established from local integer counters at startup.
     */
    int maxIterations() default 0;
}
