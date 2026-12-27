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
package org.apache.seata.spring.boot.autoconfigure;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Register Seata's property types before configuration is read. The environment
 * event is common to Spring Boot 2, 3 and 4, while the original
 * {@code org.springframework.boot.env.EnvironmentPostProcessor} was removed in 4.2.
 */
public interface SeataEnvironmentPostProcessor
        extends ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {

    @Override
    default void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        postProcessEnvironment(event.getEnvironment(), event.getSpringApplication());
    }

    void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application);

    @Override
    default int getOrder() {
        // Run after Spring Cloud bootstrap (+5) and just before Boot's environment post-processors (+10).
        return Ordered.HIGHEST_PRECEDENCE + 9;
    }
}
