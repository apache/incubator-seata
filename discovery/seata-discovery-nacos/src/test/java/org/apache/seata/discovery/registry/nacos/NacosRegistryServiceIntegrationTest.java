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
package org.apache.seata.discovery.registry.nacos;

import com.alibaba.nacos.api.naming.NamingService;
import org.apache.seata.common.util.ReflectionUtil;
import org.apache.seata.config.ConfigurationFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;

/**
 * Integration tests for {@link NacosRegistryServiceImpl} against a real Nacos server.
 *
 * <p>These tests require a running Nacos server on 127.0.0.1:8848 and are only enabled with
 * {@code -DnacosCaseEnabled=true}. CI provides a {@code nacos/nacos-server} container for the
 * service-test jobs (see .github/workflows/build.yml), so the Nacos client is exercised for
 * real instead of being mocked. Registration and unregistration are additionally verified
 * through the server's open API to assert the effective server-side instance list.
 */
@EnabledIfSystemProperty(named = "nacosCaseEnabled", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class NacosRegistryServiceIntegrationTest {

    private static final String TX_SERVICE_GROUP = "default_tx_group";

    private static final String CLUSTER_NAME = "default";

    private static final String SERVICE_NAME = "seata-server";

    private static final String SERVICE_GROUP = "SEATA_GROUP";

    // every test uses its own ports so instances left behind by earlier tests
    // (their client connection is still open) can never affect the assertions
    private static final InetSocketAddress ADDRESS_1 = new InetSocketAddress("127.0.0.1", 8091);

    private static final InetSocketAddress ADDRESS_2 = new InetSocketAddress("127.0.0.1", 8092);

    private static final InetSocketAddress ADDRESS_3 = new InetSocketAddress("127.0.0.1", 8093);

    private static final InetSocketAddress ADDRESS_4 = new InetSocketAddress("127.0.0.1", 8094);

    private static final InetSocketAddress ADDRESS_5 = new InetSocketAddress("127.0.0.1", 8095);

    private static final long POLL_INTERVAL_MILLIS = 200L;

    private static final long POLL_TIMEOUT_MILLIS = 30_000L;

    private static NacosRegistryServiceImpl registryService;

    @BeforeAll
    public static void init() throws Exception {
        // reset the static state first: other test classes of this module replace the static
        // NamingService with mocks and their cleanup may silently fail to restore it, which
        // would route every call of this class into a mock instead of the real server
        resetStaticState();
        // reload the file configuration for the same reason: it may have been replaced by a
        // mock returning bogus registry parameters
        ConfigurationFactory.reload();
        System.setProperty("serverAddr", "127.0.0.1:8848");
        System.setProperty("service.vgroupMapping." + TX_SERVICE_GROUP, CLUSTER_NAME);
        registryService = NacosRegistryServiceImpl.getInstance();
    }

    @AfterAll
    public static void cleanUp() throws Exception {
        try {
            registryService.close();
        } finally {
            System.clearProperty("serverAddr");
            System.clearProperty("service.vgroupMapping." + TX_SERVICE_GROUP);
            resetStaticState();
        }
    }

    private static void resetStaticState() throws Exception {
        setStaticFieldValue("naming", null);
        setStaticFieldValue("namingMaintain", null);
        setStaticFieldValue("instance", null);
        setStaticFieldValue("useSLBWay", Boolean.FALSE);
        staticFieldMap("LISTENER_SERVICE_MAP").clear();
        staticFieldMap("CLUSTER_ADDRESS_MAP").clear();
    }

    private static void setStaticFieldValue(String fieldName, Object value) throws Exception {
        Field field = NacosRegistryServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(null, value);
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<String, Object> staticFieldMap(String fieldName) throws Exception {
        Field field = NacosRegistryServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (ConcurrentMap<String, Object>) field.get(null);
    }

    @Test
    @Order(1)
    public void testRegisterAndLookup() throws Exception {
        reconnect();
        registryService.register(ADDRESS_1);

        await(
                () -> {
                    List<InetSocketAddress> addresses = lookupQuietly();
                    return addresses != null && addresses.contains(ADDRESS_1);
                },
                "lookup should return the registered address " + ADDRESS_1);
        Assertions.assertTrue(lookupQuietly().contains(ADDRESS_1));
    }

    @Test
    @Order(2)
    public void testLookupReflectsNewlyRegisteredInstance() throws Exception {
        reconnect();
        registryService.register(ADDRESS_2);
        registryService.register(ADDRESS_3);

        // register and unregister must use the same client connection: nacos ties ephemeral
        // instances to the gRPC connection that registered them, so the connection is kept for
        // the whole test and only reset between tests
        await(
                () -> {
                    List<InetSocketAddress> addresses = lookupQuietly();
                    return addresses != null && addresses.contains(ADDRESS_2) && addresses.contains(ADDRESS_3);
                },
                "lookup should return both registered addresses " + ADDRESS_2 + " and " + ADDRESS_3);
    }

    @Test
    @Order(3)
    public void testLookupReflectsUnregisteredInstance() throws Exception {
        reconnect();
        registryService.register(ADDRESS_4);
        registryService.register(ADDRESS_5);
        registryService.unregister(ADDRESS_5);

        await(
                () -> {
                    List<InetSocketAddress> addresses = lookupQuietly();
                    return addresses != null && addresses.contains(ADDRESS_4) && !addresses.contains(ADDRESS_5);
                },
                "lookup should no longer return " + ADDRESS_5 + " after unregistering it");
    }

    @Test
    @Order(4)
    public void testLookupEmptyAfterAllInstancesUnregistered() throws Exception {
        reconnect();
        registryService.register(ADDRESS_1);
        registryService.unregister(ADDRESS_1);

        await(
                () -> {
                    List<InetSocketAddress> addresses = lookupQuietly();
                    return addresses != null && addresses.isEmpty();
                },
                "lookup should return an empty list once every instance is unregistered");
    }

    @Test
    @Order(5)
    public void testCloseShutsDownNamingService() throws Exception {
        registryService.close();

        Assertions.assertNull(ReflectionUtil.getFieldValue(registryService, "naming"));
    }

    private static List<InetSocketAddress> lookupQuietly() {
        try {
            return registryService.lookup(TX_SERVICE_GROUP);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Shuts the current NamingService client down and drops it together with the subscription
     * and address caches, so the next registry call opens a fresh client connection. Each test
     * reconnects first: it owns its instances (registered and unregistered through one
     * connection), the server drops the instances of the closed connection, and the test's
     * first lookup() queries the server directly instead of reading a subscription cache
     * populated by an earlier test.
     */
    private static void reconnect() throws Exception {
        Object current = getStaticFieldValue("naming");
        if (current instanceof NamingService) {
            try {
                ((NamingService) current).shutDown();
            } catch (Exception ignore) {
                // best effort cleanup, the field is dropped anyway
            }
        }
        setStaticFieldValue("naming", null);
        staticFieldMap("LISTENER_SERVICE_MAP").clear();
        staticFieldMap("CLUSTER_ADDRESS_MAP").clear();
    }

    private static Object getStaticFieldValue(String fieldName) throws Exception {
        Field field = NacosRegistryServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + POLL_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(POLL_INTERVAL_MILLIS);
        }
        Assertions.fail(message);
    }
}
