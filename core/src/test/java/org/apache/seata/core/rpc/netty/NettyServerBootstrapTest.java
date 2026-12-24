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
package org.apache.seata.core.rpc.netty;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import org.apache.seata.common.metadata.Instance;
import org.apache.seata.discovery.registry.MultiRegistryFactory;
import org.apache.seata.discovery.registry.RegistryService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class NettyServerBootstrapTest {

    @Test
    void shutsDownAllRegistriesWhenUnregisterOrCloseFails() throws Exception {
        RegistryService<?> unregisterFails = Mockito.mock(RegistryService.class);
        RegistryService<?> closeFails = Mockito.mock(RegistryService.class);
        RegistryService<?> healthy = Mockito.mock(RegistryService.class);
        Instance instance = Mockito.mock(Instance.class);
        try (MockedStatic<MultiRegistryFactory> registries = Mockito.mockStatic(MultiRegistryFactory.class);
                MockedStatic<Instance> instances = Mockito.mockStatic(Instance.class)) {
            registries
                    .when(MultiRegistryFactory::getInstances)
                    .thenReturn(Arrays.asList(unregisterFails, closeFails, healthy));
            instances.when(Instance::getInstance).thenReturn(instance);
            Mockito.doThrow(new IOException("unregister failed"))
                    .when(unregisterFails)
                    .unregister(instance);
            Mockito.doThrow(new IOException("close failed")).when(closeFails).close();

            NettyServerConfig config = Mockito.spy(new NettyServerConfig());
            Mockito.doReturn(1).when(config).getServerWorkerThreads();
            Mockito.doReturn(0).when(config).getServerShutdownWaitTime();
            NettyServerBootstrap bootstrap = new NettyServerBootstrap(config) {
                @Override
                public int getListenPort() {
                    return 0;
                }
            };
            try {
                bootstrap.start();
                bootstrap.shutdown();
                bootstrap.shutdown();
                for (RegistryService<?> registry : Arrays.asList(unregisterFails, closeFails, healthy)) {
                    Mockito.verify(registry).register(instance);
                    Mockito.verify(registry).unregister(instance);
                    Mockito.verify(registry).close();
                }
            } finally {
                bootstrap.shutdown();
                getEventLoopGroup(bootstrap, "eventLoopGroupBoss")
                        .terminationFuture()
                        .syncUninterruptibly();
                getEventLoopGroup(bootstrap, "eventLoopGroupWorker")
                        .terminationFuture()
                        .syncUninterruptibly();
            }
        }
    }

    @Test
    void stopBeforeBindKeepsTheListenerClosed() throws Exception {
        int port;
        try (ServerSocket available = new ServerSocket(0)) {
            port = available.getLocalPort();
        }
        NettyServerConfig config = Mockito.spy(new NettyServerConfig());
        Mockito.doReturn(port).when(config).getServerListenPort();
        Mockito.doReturn(1).when(config).getServerWorkerThreads();
        CountDownLatch configuring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
                    configuring.countDown();
                    Assertions.assertTrue(release.await(10, TimeUnit.SECONDS));
                    return 128;
                })
                .when(config)
                .getSoBackLogSize();
        NettyServerBootstrap bootstrap = new NettyServerBootstrap(config);
        RegistryService<?> registry = Mockito.mock(RegistryService.class);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> startup = caller.submit(() -> {
                try (MockedStatic<MultiRegistryFactory> registries = Mockito.mockStatic(MultiRegistryFactory.class)) {
                    registries.when(MultiRegistryFactory::getInstances).thenReturn(Collections.singletonList(registry));
                    bootstrap.start();
                }
            });
            Assertions.assertTrue(configuring.await(5, TimeUnit.SECONDS));
            bootstrap.stopAcceptingConnections();
            release.countDown();
            startup.get(5, TimeUnit.SECONDS);
            Mockito.verifyNoInteractions(registry);
            try (Socket connection = new Socket()) {
                Assertions.assertThrows(
                        ConnectException.class,
                        () -> connection.connect(new InetSocketAddress("127.0.0.1", port), 2000));
            }
        } finally {
            release.countDown();
            caller.shutdownNow();
            bootstrap.shutdown();
        }
    }

    @Test
    void testNioEventLoopGroups() {
        NettyServerBootstrap bootstrap;
        try (MockedStatic<NettyServerConfig> mockedConfig =
                Mockito.mockStatic(NettyServerConfig.class, Mockito.CALLS_REAL_METHODS)) {
            mockedConfig.when(NettyServerConfig::enableEpoll).thenReturn(false);
            bootstrap = new NettyServerBootstrap(new NettyServerConfig());
        }

        EventLoopGroup bossGroup = getEventLoopGroup(bootstrap, "eventLoopGroupBoss");
        EventLoopGroup workerGroup = getEventLoopGroup(bootstrap, "eventLoopGroupWorker");
        try {
            Assertions.assertInstanceOf(MultiThreadIoEventLoopGroup.class, bossGroup);
            Assertions.assertInstanceOf(MultiThreadIoEventLoopGroup.class, workerGroup);
        } finally {
            bossGroup.shutdownGracefully().syncUninterruptibly();
            workerGroup.shutdownGracefully().syncUninterruptibly();
        }
    }

    private EventLoopGroup getEventLoopGroup(NettyServerBootstrap bootstrap, String fieldName) {
        try {
            java.lang.reflect.Field field = NettyServerBootstrap.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            return (EventLoopGroup) field.get(bootstrap);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to access Netty server event loop group: " + fieldName, e);
        }
    }
}
