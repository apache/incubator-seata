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
package org.apache.seata.discovery.registry.namingserver;

import org.apache.seata.discovery.registry.RegistryService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link NamingserverRegistryProvider} and {@link NamingRegistryException}.
 */
public class NamingserverRegistryProviderTest {

    @BeforeAll
    public static void beforeClass() {
        System.setProperty("registry.seata.namespace", "dev");
        System.setProperty("registry.seata.cluster", "cluster1");
        System.setProperty("registry.seata.server-addr", "127.0.0.1:8080");
        // USERNAME/PASSWORD are captured in the static initializer of the service class, keep
        // them consistent with the other test classes regardless of class loading order
        System.setProperty("registry.seata.username", "seata");
        System.setProperty("registry.seata.password", "seata");
    }

    @AfterAll
    public static void afterClass() {
        System.clearProperty("registry.seata.namespace");
        System.clearProperty("registry.seata.cluster");
        System.clearProperty("registry.seata.server-addr");
        System.clearProperty("registry.seata.username");
        System.clearProperty("registry.seata.password");
    }

    @Test
    public void testProvide() {
        RegistryService registryService = new NamingserverRegistryProvider().provide();

        Assertions.assertNotNull(registryService);
        Assertions.assertInstanceOf(NamingserverRegistryServiceImpl.class, registryService);
    }

    @Test
    public void testNamingRegistryExceptionKeepsMessageAndCause() {
        IllegalArgumentException cause = new IllegalArgumentException("boom");

        NamingRegistryException byMessage = new NamingRegistryException("message only");
        Assertions.assertEquals("message only", byMessage.getMessage());
        Assertions.assertNull(byMessage.getCause());

        NamingRegistryException byMessageAndCause = new NamingRegistryException("with cause", cause);
        Assertions.assertEquals("with cause", byMessageAndCause.getMessage());
        Assertions.assertSame(cause, byMessageAndCause.getCause());

        NamingRegistryException byCause = new NamingRegistryException(cause);
        Assertions.assertSame(cause, byCause.getCause());
    }
}
