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
package org.apache.seata.discovery.registry.raft;

import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.discovery.registry.RegistryService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link RaftRegistryProvider}.
 */
public class RaftRegistryProviderTest {

    @BeforeAll
    public static void beforeClass() {
        // static fields of the service (token validity, credentials) are captured in its static
        // initializer; keep the properties consistent with RaftRegistryServiceImplTest so this
        // class can load the service first without changing those captured values
        System.setProperty("service.vgroupMapping.tx", "default");
        System.setProperty("registry.raft.username", "seata");
        System.setProperty("registry.raft.password", "seata");
        System.setProperty("registry.raft.serverAddr", "127.0.0.1:8092");
        System.setProperty("registry.raft.tokenValidityInMilliseconds", "10000");
        ConfigurationFactory.getInstance();
    }

    @AfterAll
    public static void afterClass() {
        System.clearProperty("service.vgroupMapping.tx");
        System.clearProperty("registry.raft.username");
        System.clearProperty("registry.raft.password");
        System.clearProperty("registry.raft.serverAddr");
        System.clearProperty("registry.raft.tokenValidityInMilliseconds");
        System.clearProperty("registry.preferredNetworks");
    }

    @Test
    public void testProvide() {
        RegistryService<?> service = new RaftRegistryProvider().provide();

        Assertions.assertNotNull(service);
        Assertions.assertInstanceOf(RaftRegistryServiceImpl.class, service);

        // the provider hands out the shared singleton
        Assertions.assertSame(service, new RaftRegistryProvider().provide());
    }
}
