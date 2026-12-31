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
package org.apache.seata.server.spring.listener;

import org.apache.seata.common.holder.ObjectHolder;
import org.apache.seata.core.constants.ConfigurationKeys;
import org.apache.seata.spring.boot.autoconfigure.SeataCoreEnvironmentPostProcessor;
import org.apache.seata.spring.boot.autoconfigure.SeataServerEnvironmentPostProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.apache.seata.common.Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

public class ClearServerServicePortInitializerTest {

    private static final int FORK_TEST_RANGE_MIN = 20000;
    private static final int FORK_TEST_RANGE_MAX = 30000;
    private static final int MAX_PAIR_ATTEMPTS = 5;

    @Test
    void assignsAvailablePortWhenServerPortIsZeroAndPropagatesConsistently() {
        Object previousEnv = ObjectHolder.INSTANCE.getObject(OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT);
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        StandardEnvironment env1 = new StandardEnvironment();
        StandardEnvironment env2 = new StandardEnvironment();
        try (MockedStatic<SeataCoreEnvironmentPostProcessor> core =
                        mockStatic(SeataCoreEnvironmentPostProcessor.class);
                MockedStatic<SeataServerEnvironmentPostProcessor> server =
                        mockStatic(SeataServerEnvironmentPostProcessor.class)) {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();
            ServerApplicationListener listener = new ServerApplicationListener();

            env1.getPropertySources()
                    .addFirst(new MapPropertySource("inlined", Collections.singletonMap("server.port", "0")));
            ApplicationEnvironmentPreparedEvent event1 = preparedEvent(env1);

            System.setProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, "19999");
            initializer.onApplicationEvent(event1);

            String port1 = env1.getProperty("server.port");
            assertTrue(port1 != null && Integer.parseInt(port1) > 0);
            assertTrue(ClearServerServicePortInitializer.isPortAvailable(Integer.parseInt(port1)));

            listener.onApplicationEvent(event1);
            assertEquals(port1, env1.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL));
            assertEquals(port1, env1.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CONFIG));
            assertEquals(port1, System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL));

            env2.getPropertySources()
                    .addFirst(new MapPropertySource("inlined", Collections.singletonMap("server.port", "0")));
            ApplicationEnvironmentPreparedEvent event2 = preparedEvent(env2);

            initializer.onApplicationEvent(event2);
            String port2 = env2.getProperty("server.port");
            assertTrue(port2 != null && Integer.parseInt(port2) > 0);
            assertNotEquals(port1, port2);
        } finally {
            ClearServerServicePortInitializer.releaseReservation(env1);
            ClearServerServicePortInitializer.releaseReservation(env2);
            restoreSpringEnvironment(previousEnv);
            if (previousPortProp == null) {
                System.clearProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
            } else {
                System.setProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
            }
        }
    }

    @Test
    void doesNotOverrideExplicitServerPortServicePortOrCliArg() {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();

            StandardEnvironment explicitServerPortEnv = new StandardEnvironment();
            explicitServerPortEnv
                    .getPropertySources()
                    .addFirst(new MapPropertySource("explicit", Collections.singletonMap("server.port", "18888")));
            ApplicationEnvironmentPreparedEvent explicitServerPortEvent = preparedEvent(explicitServerPortEnv);
            initializer.onApplicationEvent(explicitServerPortEvent);
            assertEquals("18888", explicitServerPortEnv.getProperty("server.port"));
            assertFalse(explicitServerPortEnv
                    .getPropertySources()
                    .contains(ClearServerServicePortInitializer.TEST_SERVER_PORT_PROPERTY_SOURCE));

            StandardEnvironment explicitServicePortEnv = new StandardEnvironment();
            Map<String, Object> serviceProps = new HashMap<>();
            serviceProps.put("server.port", "0");
            serviceProps.put(ConfigurationKeys.SERVER_SERVICE_PORT_CONFIG, "18889");
            explicitServicePortEnv
                    .getPropertySources()
                    .addFirst(new MapPropertySource("explicitService", serviceProps));
            ApplicationEnvironmentPreparedEvent explicitServicePortEvent = preparedEvent(explicitServicePortEnv);
            initializer.onApplicationEvent(explicitServicePortEvent);
            assertEquals("0", explicitServicePortEnv.getProperty("server.port"));
            assertEquals("18889", explicitServicePortEnv.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CONFIG));

            StandardEnvironment cliArgEnv = new StandardEnvironment();
            cliArgEnv
                    .getPropertySources()
                    .addFirst(new MapPropertySource("cli", Collections.singletonMap("server.port", "0")));
            ApplicationEnvironmentPreparedEvent cliArgEvent = preparedEvent(cliArgEnv, "-p", "18890");
            initializer.onApplicationEvent(cliArgEvent);
            assertEquals("0", cliArgEnv.getProperty("server.port"));
            assertFalse(cliArgEnv
                    .getPropertySources()
                    .contains(ClearServerServicePortInitializer.TEST_SERVER_PORT_PROPERTY_SOURCE));
        } finally {
            if (previousPortProp == null) {
                System.clearProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
            } else {
                System.setProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
            }
        }
    }

    @Test
    void contextClosedAndApplicationFailedReleaseOnlyOwnPortReservation(@TempDir Path tempDir) {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        String previousLockDir = System.getProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY);
        StandardEnvironment env1 = new StandardEnvironment();
        StandardEnvironment env2 = new StandardEnvironment();
        System.setProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, tempDir.toString());
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();

            env1.getPropertySources()
                    .addFirst(new MapPropertySource("inlined1", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(env1));
            int port1 = Integer.parseInt(env1.getProperty("server.port"));

            env2.getPropertySources()
                    .addFirst(new MapPropertySource("inlined2", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(env2));
            int port2 = Integer.parseInt(env2.getProperty("server.port"));

            assertNull(ClearServerServicePortInitializer.tryReservePort(port1, tempDir));
            assertNull(ClearServerServicePortInitializer.tryReservePort(port2, tempDir));

            System.setProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, "18891");
            ConfigurableApplicationContext context1 = mock(ConfigurableApplicationContext.class);
            when(context1.getEnvironment()).thenReturn(env1);
            initializer.onApplicationEvent(new ContextClosedEvent(context1));
            assertNull(System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL));

            try (ClearServerServicePortInitializer.PortReservation reacquired1 =
                    ClearServerServicePortInitializer.tryReservePort(port1, tempDir)) {
                assertNotNull(reacquired1);
            }
            assertNull(ClearServerServicePortInitializer.tryReservePort(port2, tempDir));

            ConfigurableApplicationContext context2 = mock(ConfigurableApplicationContext.class);
            when(context2.getEnvironment()).thenReturn(env2);
            initializer.onApplicationEvent(new ApplicationFailedEvent(
                    new SpringApplication(ClearServerServicePortInitializerTest.class),
                    new String[0],
                    context2,
                    new IllegalStateException("mock startup failure")));

            try (ClearServerServicePortInitializer.PortReservation reacquired2 =
                    ClearServerServicePortInitializer.tryReservePort(port2, tempDir)) {
                assertNotNull(reacquired2);
            }
        } finally {
            ClearServerServicePortInitializer.releaseReservation(env1);
            ClearServerServicePortInitializer.releaseReservation(env2);
            restoreSystemProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, previousLockDir);
            restoreSystemProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
        }
    }

    @Test
    void applicationFailedBeforeContextCreationReleasesOnlyOwnReservation(@TempDir Path tempDir) {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        String previousLockDir = System.getProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY);
        SpringApplication app1 = new SpringApplication(ClearServerServicePortInitializerTest.class);
        SpringApplication app2 = new SpringApplication(ClearServerServicePortInitializerTest.class);
        StandardEnvironment env1 = new StandardEnvironment();
        StandardEnvironment env2 = new StandardEnvironment();
        System.setProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, tempDir.toString());
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();

            env1.getPropertySources()
                    .addFirst(new MapPropertySource("inlined1", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(app1, env1));
            int port1 = Integer.parseInt(env1.getProperty("server.port"));

            env2.getPropertySources()
                    .addFirst(new MapPropertySource("inlined2", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(app2, env2));
            int port2 = Integer.parseInt(env2.getProperty("server.port"));

            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env1));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app1));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env2));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app2));
            assertNull(ClearServerServicePortInitializer.tryReservePort(port1, tempDir));
            assertNull(ClearServerServicePortInitializer.tryReservePort(port2, tempDir));

            ApplicationFailedEvent preContextFailure = new ApplicationFailedEvent(
                    app1, new String[0], null, new IllegalStateException("failure before context creation"));
            initializer.onApplicationEvent(preContextFailure);

            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(env1));
            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(app1));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env2));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app2));

            try (ClearServerServicePortInitializer.PortReservation reacquired1 =
                    ClearServerServicePortInitializer.tryReservePort(port1, tempDir)) {
                assertNotNull(reacquired1);
            }
            assertNull(ClearServerServicePortInitializer.tryReservePort(port2, tempDir));

            // Duplicate failure event for app1 is a no-op and must not release app2
            initializer.onApplicationEvent(preContextFailure);
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env2));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app2));
            assertNull(ClearServerServicePortInitializer.tryReservePort(port2, tempDir));

            // Normal close of app2 releases both environment and SpringApplication tracking entries
            ConfigurableApplicationContext context2 = mock(ConfigurableApplicationContext.class);
            when(context2.getEnvironment()).thenReturn(env2);
            initializer.onApplicationEvent(new ContextClosedEvent(context2));

            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(env2));
            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(app2));
            try (ClearServerServicePortInitializer.PortReservation reacquired2 =
                    ClearServerServicePortInitializer.tryReservePort(port2, tempDir)) {
                assertNotNull(reacquired2);
            }
        } finally {
            ClearServerServicePortInitializer.releaseReservation(env1, app1);
            ClearServerServicePortInitializer.releaseReservation(env2, app2);
            restoreSystemProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, previousLockDir);
            restoreSystemProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
        }
    }

    @Test
    void reusedSpringApplicationPreContextFailurePreservesActiveContextReservation(@TempDir Path tempDir) {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        String previousLockDir = System.getProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY);
        SpringApplication app = new SpringApplication(ClearServerServicePortInitializerTest.class);
        StandardEnvironment env1 = new StandardEnvironment();
        StandardEnvironment env2 = new StandardEnvironment();
        System.setProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, tempDir.toString());
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();

            env1.getPropertySources()
                    .addFirst(new MapPropertySource("inlined1", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(app, env1));
            int port1 = Integer.parseInt(env1.getProperty("server.port"));

            env2.getPropertySources()
                    .addFirst(new MapPropertySource("inlined2", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(app, env2));
            int port2 = Integer.parseInt(env2.getProperty("server.port"));
            assertNotEquals(port1, port2);

            initializer.onApplicationEvent(new ApplicationFailedEvent(
                    app, new String[0], null, new IllegalStateException("second run failed before context")));

            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(env2));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env1));
            assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app));
            try (ClearServerServicePortInitializer.PortReservation reacquired2 =
                    ClearServerServicePortInitializer.tryReservePort(port2, tempDir)) {
                assertNotNull(reacquired2);
            }
            assertNull(ClearServerServicePortInitializer.tryReservePort(port1, tempDir));

            ConfigurableApplicationContext context1 = mock(ConfigurableApplicationContext.class);
            when(context1.getEnvironment()).thenReturn(env1);
            initializer.onApplicationEvent(new ContextClosedEvent(context1));

            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(env1));
            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(app));
            try (ClearServerServicePortInitializer.PortReservation reacquired1 =
                    ClearServerServicePortInitializer.tryReservePort(port1, tempDir)) {
                assertNotNull(reacquired1);
            }
        } finally {
            ClearServerServicePortInitializer.releaseReservation(env1, app);
            ClearServerServicePortInitializer.releaseReservation(env2, app);
            restoreSystemProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, previousLockDir);
            restoreSystemProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
        }
    }

    @Test
    void applicationFailedWithDifferentContextEnvironmentFallsBackToSpringApplication(@TempDir Path tempDir) {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        String previousLockDir = System.getProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY);
        SpringApplication app = new SpringApplication(ClearServerServicePortInitializerTest.class);
        StandardEnvironment preparedEnv = new StandardEnvironment();
        StandardEnvironment replacedEnv = new StandardEnvironment();
        System.setProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, tempDir.toString());
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();

            preparedEnv
                    .getPropertySources()
                    .addFirst(new MapPropertySource("inlined", Collections.singletonMap("server.port", "0")));
            initializer.onApplicationEvent(preparedEvent(app, preparedEnv));
            int port = Integer.parseInt(preparedEnv.getProperty("server.port"));
            assertNull(ClearServerServicePortInitializer.tryReservePort(port, tempDir));

            ConfigurableApplicationContext context = mock(ConfigurableApplicationContext.class);
            when(context.getEnvironment()).thenReturn(replacedEnv);
            initializer.onApplicationEvent(new ApplicationFailedEvent(
                    app, new String[0], context, new IllegalStateException("failure with replaced environment")));

            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(preparedEnv));
            assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(app));
            try (ClearServerServicePortInitializer.PortReservation reacquired =
                    ClearServerServicePortInitializer.tryReservePort(port, tempDir)) {
                assertNotNull(reacquired);
            }
        } finally {
            ClearServerServicePortInitializer.releaseReservation(preparedEnv, app);
            restoreSystemProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, previousLockDir);
            restoreSystemProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
        }
    }

    @Test
    void concurrentPreContextFailuresAndClosesReleaseAllReservations(@TempDir Path tempDir) throws Exception {
        String previousPortProp = System.getProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        String previousLockDir = System.getProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY);
        System.setProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, tempDir.toString());
        int workerCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<StandardEnvironment> environments = Collections.synchronizedList(new ArrayList<>());
        List<SpringApplication> applications = Collections.synchronizedList(new ArrayList<>());
        try {
            ClearServerServicePortInitializer initializer = new ClearServerServicePortInitializer();
            CountDownLatch ready = new CountDownLatch(workerCount);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();

            for (int i = 0; i < workerCount; i++) {
                final boolean failWithoutContext = (i % 2 == 0);
                futures.add(executor.submit(() -> {
                    SpringApplication app = new SpringApplication(ClearServerServicePortInitializerTest.class);
                    StandardEnvironment env = new StandardEnvironment();
                    environments.add(env);
                    applications.add(app);
                    env.getPropertySources()
                            .addFirst(new MapPropertySource("inlined", Collections.singletonMap("server.port", "0")));
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));

                    initializer.onApplicationEvent(preparedEvent(app, env));
                    int port = Integer.parseInt(env.getProperty("server.port"));
                    assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(env));
                    assertTrue(ClearServerServicePortInitializer.hasTrackedReservation(app));

                    if (failWithoutContext) {
                        initializer.onApplicationEvent(new ApplicationFailedEvent(
                                app, new String[0], null, new IllegalStateException("concurrent failure")));
                    } else {
                        ConfigurableApplicationContext context = mock(ConfigurableApplicationContext.class);
                        when(context.getEnvironment()).thenReturn(env);
                        initializer.onApplicationEvent(new ContextClosedEvent(context));
                    }
                    return port;
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            List<Integer> ports = new ArrayList<>();
            for (Future<Integer> future : futures) {
                ports.add(future.get(20, TimeUnit.SECONDS));
            }
            for (StandardEnvironment env : environments) {
                assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(env));
            }
            for (SpringApplication app : applications) {
                assertFalse(ClearServerServicePortInitializer.hasTrackedReservation(app));
            }
            for (int port : ports) {
                try (ClearServerServicePortInitializer.PortReservation reacquired =
                        ClearServerServicePortInitializer.tryReservePort(port, tempDir)) {
                    assertNotNull(reacquired);
                }
            }
        } finally {
            executor.shutdownNow();
            for (StandardEnvironment env : environments) {
                ClearServerServicePortInitializer.releaseReservation(env);
            }
            for (SpringApplication app : applications) {
                ClearServerServicePortInitializer.releaseReservation(null, app);
            }
            restoreSystemProperty(ClearServerServicePortInitializer.PORT_LOCK_DIR_PROPERTY, previousLockDir);
            restoreSystemProperty(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL, previousPortProp);
        }
    }

    @Test
    void resolveBucketUsesSurefireForkNumberAndFallsBackOnInvalidValue() {
        String previousForkNumber = System.getProperty(ClearServerServicePortInitializer.FORK_NUMBER_PROPERTY);
        try {
            System.setProperty(ClearServerServicePortInitializer.FORK_NUMBER_PROPERTY, "1");
            int bucket1 = ClearServerServicePortInitializer.resolveBucket();
            System.setProperty(ClearServerServicePortInitializer.FORK_NUMBER_PROPERTY, "2");
            int bucket2 = ClearServerServicePortInitializer.resolveBucket();
            assertEquals(1, bucket1);
            assertEquals(2, bucket2);
            assertNotEquals(bucket1, bucket2);

            System.setProperty(ClearServerServicePortInitializer.FORK_NUMBER_PROPERTY, "${surefire.forkNumber}");
            int fallbackBucket = ClearServerServicePortInitializer.resolveBucket();
            assertTrue(fallbackBucket >= 0 && fallbackBucket < 8);
        } finally {
            restoreSystemProperty(ClearServerServicePortInitializer.FORK_NUMBER_PROPERTY, previousForkNumber);
        }
    }

    @Test
    void overlappingForkStartupsReserveDistinctPortsBeforeBind(@TempDir Path tempDir) throws Exception {
        Path lockDir = ClearServerServicePortInitializer.resolveLockDir();
        Set<Integer> triedRangeStarts = new HashSet<>();

        for (int attempt = 0; attempt < MAX_PAIR_ATTEMPTS; attempt++) {
            int rangeStart = findAdjacentAvailablePortRange(lockDir, triedRangeStarts);
            triedRangeStarts.add(rangeStart);

            Path attemptDir = Files.createDirectories(tempDir.resolve("attempt-" + attempt));
            Path ready1 = attemptDir.resolve("fork1.ready");
            Path ready2 = attemptDir.resolve("fork2.ready");
            Path goBind = attemptDir.resolve("go.bind");
            Path bound1 = attemptDir.resolve("fork1.bound");
            Path bound2 = attemptDir.resolve("fork2.bound");
            Path release = attemptDir.resolve("release.signal");
            Path log1 = attemptDir.resolve("fork1.log");
            Path log2 = attemptDir.resolve("fork2.log");

            Process process1 = null;
            Process process2 = null;
            try {
                process1 =
                        startForkWorker(lockDir, rangeStart, rangeStart + 2, 0, ready1, goBind, bound1, release, log1);
                process2 =
                        startForkWorker(lockDir, rangeStart, rangeStart + 2, 0, ready2, goBind, bound2, release, log2);

                int port1 = Integer.parseInt(waitForFileContent(ready1, Duration.ofSeconds(20), process1, log1));
                int port2 = Integer.parseInt(waitForFileContent(ready2, Duration.ofSeconds(20), process2, log2));

                assertNotEquals(port1, port2);
                assertNull(ClearServerServicePortInitializer.tryReservePort(port1, lockDir));
                assertNull(ClearServerServicePortInitializer.tryReservePort(port2, lockDir));

                if (!isPortInPair(port1, rangeStart) || !isPortInPair(port2, rangeStart)) {
                    if (attempt < MAX_PAIR_ATTEMPTS - 1) {
                        continue;
                    }
                    fail("Expected both fork workers to reserve ports within ["
                            + rangeStart
                            + ", "
                            + (rangeStart + 2)
                            + "), but got port1="
                            + port1
                            + ", port2="
                            + port2);
                }

                Files.write(goBind, "bind".getBytes(StandardCharsets.UTF_8));

                int boundPort1;
                int boundPort2;
                try {
                    boundPort1 = Integer.parseInt(waitForFileContent(bound1, Duration.ofSeconds(20), process1, log1));
                    boundPort2 = Integer.parseInt(waitForFileContent(bound2, Duration.ofSeconds(20), process2, log2));
                } catch (AssertionError ex) {
                    if (attempt < MAX_PAIR_ATTEMPTS - 1 && isExternalBindConflict(log1, log2)) {
                        continue;
                    }
                    throw ex;
                }
                assertEquals(port1, boundPort1);
                assertEquals(port2, boundPort2);

                Files.write(release, "release".getBytes(StandardCharsets.UTF_8));

                assertTrue(process1.waitFor(20, TimeUnit.SECONDS), () -> "Fork 1 timed out:\n" + readLog(log1));
                assertTrue(process2.waitFor(20, TimeUnit.SECONDS), () -> "Fork 2 timed out:\n" + readLog(log2));
                assertEquals(0, process1.exitValue(), () -> "Fork 1 failed:\n" + readLog(log1));
                assertEquals(0, process2.exitValue(), () -> "Fork 2 failed:\n" + readLog(log2));

                try (ClearServerServicePortInitializer.PortReservation reacquired1 =
                                ClearServerServicePortInitializer.tryReservePort(port1, lockDir);
                        ClearServerServicePortInitializer.PortReservation reacquired2 =
                                ClearServerServicePortInitializer.tryReservePort(port2, lockDir)) {
                    assertNotNull(reacquired1);
                    assertNotNull(reacquired2);
                }
                return;
            } finally {
                destroyQuietly(process1);
                destroyQuietly(process2);
            }
        }
    }

    private static boolean isPortInPair(int port, int rangeStart) {
        return port >= rangeStart && port < rangeStart + 2;
    }

    private static boolean isExternalBindConflict(Path log1, Path log2) {
        return readLog(log1).contains("java.net.BindException") || readLog(log2).contains("java.net.BindException");
    }

    private static int findAdjacentAvailablePortRange(Path lockDir, Set<Integer> excludedRangeStarts) {
        int pairCount = (FORK_TEST_RANGE_MAX - FORK_TEST_RANGE_MIN) / 2;
        int startPairIndex = ThreadLocalRandom.current().nextInt(pairCount);
        for (int offset = 0; offset < pairCount; offset++) {
            int candidate = FORK_TEST_RANGE_MIN + ((startPairIndex + offset) % pairCount) * 2;
            if (excludedRangeStarts.contains(candidate)) {
                continue;
            }
            try (ClearServerServicePortInitializer.PortReservation first =
                    ClearServerServicePortInitializer.tryReservePort(candidate, lockDir)) {
                if (first == null) {
                    continue;
                }
                try (ClearServerServicePortInitializer.PortReservation second =
                        ClearServerServicePortInitializer.tryReservePort(candidate + 1, lockDir)) {
                    if (second != null) {
                        return candidate;
                    }
                }
            }
        }
        throw new IllegalStateException("Failed to find two adjacent available ports for fork test");
    }

    private static Process startForkWorker(
            Path lockDir,
            int minPort,
            int maxPort,
            int bucket,
            Path readyFile,
            Path goBindFile,
            Path boundFile,
            Path releaseFile,
            Path logFile)
            throws IOException {
        Path javaBin = Paths.get(System.getProperty("java.home"), "bin", "java");
        ProcessBuilder pb = new ProcessBuilder(
                javaBin.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                PortReservationForkWorker.class.getName(),
                lockDir.toString(),
                String.valueOf(minPort),
                String.valueOf(maxPort),
                String.valueOf(bucket),
                readyFile.toString(),
                goBindFile.toString(),
                boundFile.toString(),
                releaseFile.toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        return pb.start();
    }

    private static String waitForFileContent(Path file, Duration timeout, Process process, Path logFile)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
                if (!content.isEmpty()) {
                    return content;
                }
            }
            if (!process.isAlive()) {
                throw new AssertionError(
                        "Fork worker exited prematurely with code " + process.exitValue() + ":\n" + readLog(logFile));
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("Timed out waiting for file " + file + ":\n" + readLog(logFile));
    }

    private static String readLog(Path logFile) {
        if (!Files.exists(logFile)) {
            return "<no log>";
        }
        try {
            return new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "<failed to read log: " + ex.getMessage() + ">";
        }
    }

    private static void destroyQuietly(Process process) {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void restoreSystemProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }

    private static ApplicationEnvironmentPreparedEvent preparedEvent(StandardEnvironment env, String... args) {
        return preparedEvent(null, env, args);
    }

    private static ApplicationEnvironmentPreparedEvent preparedEvent(
            SpringApplication application, StandardEnvironment env, String... args) {
        ApplicationEnvironmentPreparedEvent event = mock(ApplicationEnvironmentPreparedEvent.class);
        when(event.getSpringApplication()).thenReturn(application);
        when(event.getEnvironment()).thenReturn(env);
        when(event.getArgs()).thenReturn(args);
        return event;
    }

    @SuppressWarnings("unchecked")
    private static void restoreSpringEnvironment(Object previousEnvironment) {
        if (previousEnvironment != null) {
            ObjectHolder.INSTANCE.setObject(OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT, previousEnvironment);
        } else {
            Map<String, Object> objects =
                    (Map<String, Object>) ReflectionTestUtils.getField(ObjectHolder.class, "OBJECT_MAP");
            if (objects != null) {
                objects.remove(OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT);
            }
        }
    }

    public static final class PortReservationForkWorker {

        public static void main(String[] args) throws Exception {
            Path lockDir = Paths.get(args[0]);
            int minPort = Integer.parseInt(args[1]);
            int maxPort = Integer.parseInt(args[2]);
            int bucket = Integer.parseInt(args[3]);
            Path readyFile = Paths.get(args[4]);
            Path goBindFile = Paths.get(args[5]);
            Path boundFile = Paths.get(args[6]);
            Path releaseFile = Paths.get(args[7]);

            try (ClearServerServicePortInitializer.PortReservation reservation =
                    ClearServerServicePortInitializer.allocateAvailablePortReservation(
                            lockDir, minPort, maxPort, bucket)) {
                int port = reservation.getPort();
                writeAtomically(readyFile, String.valueOf(port));
                waitForSignal(goBindFile, 20_000L);
                try (ServerSocket socket = new ServerSocket()) {
                    socket.setReuseAddress(false);
                    socket.bind(new InetSocketAddress(port), 1);
                    writeAtomically(boundFile, String.valueOf(socket.getLocalPort()));
                    waitForSignal(releaseFile, 20_000L);
                }
            }
        }

        private static void writeAtomically(Path target, String content) throws IOException {
            Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }

        private static void waitForSignal(Path signalFile, long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                if (Files.exists(signalFile)) {
                    return;
                }
                Thread.sleep(20L);
            }
            throw new IllegalStateException("Timed out waiting for signal file: " + signalFile);
        }
    }
}
