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
package org.apache.seata.server.coordinator;

import org.apache.seata.common.holder.ObjectHolder;
import org.apache.seata.common.metadata.Instance;
import org.apache.seata.core.protocol.HeartbeatMessage;
import org.apache.seata.core.protocol.MessageType;
import org.apache.seata.core.protocol.ProtocolConstants;
import org.apache.seata.core.protocol.transaction.GlobalBeginRequest;
import org.apache.seata.core.rpc.netty.NettyPoolKey;
import org.apache.seata.core.rpc.netty.NettyRemotingServer;
import org.apache.seata.core.rpc.netty.NettyServerConfig;
import org.apache.seata.discovery.registry.MultiRegistryFactory;
import org.apache.seata.discovery.registry.RegistryService;
import org.apache.seata.server.coordinator.BranchReportShutdownTest.Peer;
import org.apache.seata.spring.boot.autoconfigure.SeataCoreEnvironmentPostProcessor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.seata.common.Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT;

class RegistrationShutdownTest {

    @BeforeAll
    static void initializeConfiguration() {
        // This isolated test fork starts a real network listener without starting the application TC.
        ObjectHolder.INSTANCE.setObject(OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT, new MockEnvironment());
        SeataCoreEnvironmentPostProcessor.init();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopsListeningWhileRegistryRegistrationIsPending(boolean registrationFails) throws Exception {
        int port;
        try (ServerSocket available = new ServerSocket(0)) {
            port = available.getLocalPort();
        }
        NettyServerConfig config = Mockito.spy(new NettyServerConfig());
        Mockito.doReturn(port).when(config).getServerListenPort();
        Mockito.doReturn(1).when(config).getServerWorkerThreads();
        Mockito.doReturn(0).when(config).getServerShutdownWaitTime();
        ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<>());
        NettyRemotingServer server = new NettyRemotingServer(workers, config);
        RegistryService<?> untouchedRegistry = Mockito.mock(RegistryService.class);
        RegistryService<?> firstRegistry = Mockito.mock(RegistryService.class);
        RegistryService<?> registry = Mockito.mock(RegistryService.class);
        CountDownLatch registering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Instance instance = Mockito.mock(Instance.class);
        CountDownLatch unregistering = new CountDownLatch(1);
        CountDownLatch finishUnregister = new CountDownLatch(1);
        if (registrationFails) {
            Mockito.doAnswer(invocation -> {
                        unregistering.countDown();
                        Assertions.assertTrue(finishUnregister.await(30, TimeUnit.SECONDS));
                        return null;
                    })
                    .when(firstRegistry)
                    .unregister(instance);
        }
        IOException failure = new IOException("registration failed");
        Mockito.doAnswer(invocation -> {
                    registering.countDown();
                    Assertions.assertTrue(release.await(30, TimeUnit.SECONDS));
                    if (registrationFails) {
                        throw failure;
                    }
                    return null;
                })
                .when(registry)
                .register(Mockito.any(Instance.class));
        ExecutorService callers = Executors.newFixedThreadPool(2);
        Future<?> startup = callers.submit(() -> {
            try (MockedStatic<MultiRegistryFactory> registries = Mockito.mockStatic(MultiRegistryFactory.class);
                    MockedStatic<Instance> instances = Mockito.mockStatic(Instance.class)) {
                registries
                        .when(MultiRegistryFactory::getInstances)
                        .thenReturn(Arrays.asList(firstRegistry, registry, untouchedRegistry));
                instances.when(Instance::getInstance).thenReturn(instance);
                if (registrationFails) {
                    Assertions.assertSame(
                            failure,
                            Assertions.assertThrows(RuntimeException.class, server::init)
                                    .getCause());
                } else {
                    server.init();
                }
            }
        });
        try {
            Assertions.assertTrue(registering.await(10, TimeUnit.SECONDS));
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
            AtomicInteger handled = new AtomicInteger();
            CountDownLatch firstRequest = new CountDownLatch(1);
            server.registerProcessor(
                    MessageType.TYPE_GLOBAL_BEGIN,
                    (ctx, msg) -> {
                        handled.incrementAndGet();
                        firstRequest.countDown();
                    },
                    workers);
            try (Peer peer = new Peer(address, NettyPoolKey.TransactionRole.TMROLE)) {
                peer.request(1, new GlobalBeginRequest());
                Assertions.assertTrue(firstRequest.await(5, TimeUnit.SECONDS));
                if (registrationFails) {
                    release.countDown();
                    Assertions.assertTrue(unregistering.await(5, TimeUnit.SECONDS));
                    assertListenerClosed(address);
                }
                callers.submit(server::stopAcceptingRequests).get(3, TimeUnit.SECONDS);
                assertListenerClosed(address);
                peer.request(2, new GlobalBeginRequest());
                peer.send(3, ProtocolConstants.MSGTYPE_HEARTBEAT_REQUEST, HeartbeatMessage.PING);
                // The heartbeat was handled inline after the second request crossed the same connection.
                Assertions.assertEquals(3, peer.take().getId());
                Assertions.assertEquals(1, workers.getTaskCount());
                Assertions.assertEquals(1, handled.get());
                Assertions.assertFalse(startup.isDone());
            }
        } finally {
            release.countDown();
            finishUnregister.countDown();
            try {
                startup.get(10, TimeUnit.SECONDS);
            } finally {
                callers.shutdownNow();
                try (MockedStatic<Instance> instances = Mockito.mockStatic(Instance.class)) {
                    instances.when(Instance::getInstance).thenReturn(instance);
                    server.destroy();
                }
            }
        }
        Mockito.verifyNoInteractions(untouchedRegistry);
        for (RegistryService<?> attempted : Arrays.asList(firstRegistry, registry)) {
            Mockito.verify(attempted).unregister(instance);
            Mockito.verify(attempted).close();
        }
    }

    private static void assertListenerClosed(InetSocketAddress address) throws IOException {
        try (Socket another = new Socket()) {
            Assertions.assertThrows(ConnectException.class, () -> another.connect(address, 2000));
        }
    }
}
