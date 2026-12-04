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

import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.seata.common.exception.AuthenticationFailedException;
import org.apache.seata.common.exception.RetryableException;
import org.apache.seata.common.metadata.Instance;
import org.apache.seata.common.util.HttpClientUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/**
 * Mock tests for the register path of {@link NamingserverRegistryServiceImpl}: the token refresh
 * performed while registering, the response handling, and the fallback of getServiceGroup().
 */
public class NamingserverRegistryServiceImplRegisterTest {

    private static final String NAMING_ADDR = "127.0.0.1:8080";

    @BeforeAll
    public static void beforeClass() throws Exception {
        System.setProperty("registry.seata.namespace", "dev");
        System.setProperty("registry.seata.cluster", "cluster1");
        System.setProperty("registry.seata.server-addr", "127.0.0.1:8080");
        System.setProperty("registry.seata.username", "seata");
        System.setProperty("registry.seata.password", "seata");
        // create the shared instance before stopping the background health checker: its
        // constructor submits to the scheduler, and depending on test-class execution order
        // this class may be the first one to load the service
        NamingserverRegistryServiceImpl.getInstance();
        // the background health checker probes the address for real and keeps marking it
        // unhealthy, which would silently skip doRegister() and race with these tests
        Field schedulerField = NamingserverRegistryServiceImpl.class.getDeclaredField("SCHEDULED_THREAD_POOL_EXECUTOR");
        schedulerField.setAccessible(true);
        java.util.concurrent.ScheduledExecutorService scheduler =
                (java.util.concurrent.ScheduledExecutorService) schedulerField.get(null);
        scheduler.shutdownNow();
        resetTokenState();
    }

    @AfterAll
    public static void afterClass() throws Exception {
        System.clearProperty("registry.seata.namespace");
        System.clearProperty("registry.seata.cluster");
        System.clearProperty("registry.seata.server-addr");
        System.clearProperty("registry.seata.username");
        System.clearProperty("registry.seata.password");
        resetTokenState();
        restoreAmbientHealthState();
    }

    @AfterEach
    public void afterEach() throws Exception {
        resetTokenState();
        staticMap("AVAILABLE_NAMINGSERVER_MAP").clear();
    }

    @Test
    public void registersWithRefreshedTokenWhenExpired() throws Exception {
        markNamingServerHealthy();
        // tokenTimeStamp = -1 marks the cached token as expired, the login endpoint is hit first
        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            // login posts a Map payload through a different overload than the register call
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyMap(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"200\",\"data\":\"mock-jwt\"}"));
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"200\",\"data\":\"mock-jwt\"}"));

            NamingserverRegistryServiceImpl.getInstance()
                    .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR));

            httpClientUtil.verify(
                    () -> HttpClientUtil.doPost(contains("/naming/v1/register"), anyString(), anyMap(), anyInt()));
            Assertions.assertEquals("mock-jwt", NamingserverRegistryServiceImpl.jwtToken);
            Assertions.assertTrue(readLongField("tokenTimeStamp") > 0);
        }
    }

    @Test
    public void registersWithCachedTokenWhenStillValid() throws Exception {
        markNamingServerHealthy();
        Field field = NamingserverRegistryServiceImpl.class.getDeclaredField("tokenTimeStamp");
        field.setAccessible(true);
        field.setLong(null, System.currentTimeMillis());
        NamingserverRegistryServiceImpl.jwtToken = "cached-jwt";

        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"200\",\"data\":\"unused\"}"));

            NamingserverRegistryServiceImpl.getInstance()
                    .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR));

            // exactly one call: the register itself, no auth login
            httpClientUtil.verify(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()), times(1));
        }
    }

    @Test
    public void failsWhenLoginIsRejected() throws Exception {
        markNamingServerHealthy();
        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyMap(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"500\",\"data\":\"none\"}"));
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"200\",\"data\":\"unused\"}"));

            Assertions.assertThrows(
                    AuthenticationFailedException.class, () -> NamingserverRegistryServiceImpl.getInstance()
                            .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR)));
        }
    }

    @Test
    public void failsWhenLoginAnswersUnauthorized() throws Exception {
        markNamingServerHealthy();
        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyMap(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(401, "{\"code\":\"401\",\"data\":\"none\"}"));
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()))
                    .thenReturn(jsonResponse(200, "{\"code\":\"200\",\"data\":\"unused\"}"));

            Assertions.assertThrows(
                    AuthenticationFailedException.class, () -> NamingserverRegistryServiceImpl.getInstance()
                            .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR)));
        }
    }

    @Test
    public void wrapsTransportFailureAsRetryable() throws Exception {
        markNamingServerHealthy();
        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyMap(), anyMap(), anyInt()))
                    .thenThrow(new IOException("connection refused"));
            httpClientUtil
                    .when(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()))
                    .thenThrow(new IOException("connection refused"));

            Assertions.assertThrows(RetryableException.class, () -> NamingserverRegistryServiceImpl.getInstance()
                    .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR)));
        }
    }

    @Test
    public void skipsNamingServerMarkedUnhealthy() throws Exception {
        markNamingServerHealthy();
        staticMap("AVAILABLE_NAMINGSERVER_MAP").put(NAMING_ADDR, new AtomicInteger(10));

        try (MockedStatic<HttpClientUtil> httpClientUtil = mockStatic(HttpClientUtil.class)) {
            NamingserverRegistryServiceImpl.getInstance()
                    .doRegister(Instance.getInstance(), Collections.singletonList(NAMING_ADDR));

            httpClientUtil.verify(() -> HttpClientUtil.doPost(anyString(), anyString(), anyMap(), anyInt()), never());
        }
    }

    @Test
    public void getServiceGroupReadsVGroupMapping() {
        System.setProperty("service.vgroupMapping.register-test-group", "register-test-cluster");
        try {
            String cluster = NamingserverRegistryServiceImpl.getInstance().getServiceGroup("register-test-group");
            Assertions.assertEquals("register-test-cluster", cluster);
        } finally {
            System.clearProperty("service.vgroupMapping.register-test-group");
        }
    }

    @Test
    public void emptyListenerOverloadsAreNoOps() throws Exception {
        NamingserverRegistryServiceImpl service = NamingserverRegistryServiceImpl.getInstance();

        service.doRegister(Collections.singletonList(Instance.getInstance()), Collections.singletonList(NAMING_ADDR));
        service.subscribe("cluster", listener -> {});
        service.unsubscribe("cluster", listener -> {});
    }

    private static Response jsonResponse(int code, String body) {
        return new Response.Builder()
                .request(new Request.Builder().url("http://localhost").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(ResponseBody.create(body, MediaType.get("application/json")))
                .build();
    }

    private static void resetTokenState() throws Exception {
        Field timeStamp = NamingserverRegistryServiceImpl.class.getDeclaredField("tokenTimeStamp");
        timeStamp.setAccessible(true);
        timeStamp.setLong(null, -1L);
        NamingserverRegistryServiceImpl.jwtToken = null;
    }

    private static void markNamingServerHealthy() throws Exception {
        // the constructor and its background health checker probe the address for real and can
        // mark it unhealthy, which would make doRegister() skip the node silently
        staticMap("AVAILABLE_NAMINGSERVER_MAP").put(NAMING_ADDR, new AtomicInteger(0));
    }

    private static void restoreAmbientHealthState() throws Exception {
        // the constructor's real health probe marks the address unhealthy; other test classes
        // rely on that ambient state to keep doRegister() from issuing real HTTP calls
        staticMap("AVAILABLE_NAMINGSERVER_MAP").put(NAMING_ADDR, new AtomicInteger(1));
    }

    private static long readLongField(String fieldName) throws Exception {
        Field field = NamingserverRegistryServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.getLong(null);
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<String, AtomicInteger> staticMap(String fieldName) throws Exception {
        Field field = NamingserverRegistryServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (ConcurrentMap<String, AtomicInteger>) field.get(null);
    }
}
