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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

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

    private static final String SERVER_LIST_URL = "http://127.0.0.1:8848/nacos/v1/ns/instance/list?serviceName="
            + SERVICE_NAME + "&groupName=" + SERVICE_GROUP + "&clusters=" + CLUSTER_NAME;

    private static final InetSocketAddress ADDRESS_1 = new InetSocketAddress("127.0.0.1", 8091);

    private static final InetSocketAddress ADDRESS_2 = new InetSocketAddress("127.0.0.1", 8092);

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
    public void testRegisterIsVisibleOnTheServer() throws Exception {
        registryService.register(ADDRESS_2);

        await(
                () -> serverListContains(ADDRESS_1) && serverListContains(ADDRESS_2),
                "the server instance list should contain both " + ADDRESS_1 + " and " + ADDRESS_2);
    }

    @Test
    @Order(3)
    public void testUnregisterIsVisibleOnTheServer() throws Exception {
        registryService.unregister(ADDRESS_2);

        await(
                () -> !serverListContains(ADDRESS_2) && serverListContains(ADDRESS_1),
                "the server instance list should no longer contain " + ADDRESS_2);
    }

    @Test
    @Order(4)
    public void testUnregisterAllInstances() throws Exception {
        registryService.unregister(ADDRESS_1);

        await(() -> !serverListContains(ADDRESS_1), "the server instance list should no longer contain " + ADDRESS_1);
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
     * Queries the instance list through the server's open API and checks whether it contains
     * the given address. The instance id format is {@code ip#port#cluster#group@@service}.
     */
    private static boolean serverListContains(InetSocketAddress address) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(SERVER_LIST_URL).openConnection();
            connection.setConnectTimeout(3_000);
            connection.setReadTimeout(3_000);
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String body = reader.lines().collect(Collectors.joining("\n"));
                return body.contains(address.getAddress().getHostAddress() + "#" + address.getPort() + "#");
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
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
