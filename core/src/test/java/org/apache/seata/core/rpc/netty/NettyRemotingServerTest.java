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

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import org.apache.seata.common.XID;
import org.apache.seata.common.loader.EnhancedServiceLoader;
import org.apache.seata.core.protocol.MessageType;
import org.apache.seata.core.protocol.RpcMessage;
import org.apache.seata.core.protocol.transaction.GlobalBeginRequest;
import org.apache.seata.core.rpc.RegisterCheckAuthHandler;
import org.apache.seata.discovery.registry.MultiRegistryFactory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class NettyRemotingServerTest {

    private NettyRemotingServer nettyRemotingServer;

    @BeforeEach
    public void init() {
        nettyRemotingServer =
                new NettyRemotingServer(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<>()));
    }

    @Test
    public void testInit() throws NoSuchFieldException, IllegalAccessException {

        MockedStatic<EnhancedServiceLoader> enhancedServiceLoaderMockedStatic =
                Mockito.mockStatic(EnhancedServiceLoader.class);
        enhancedServiceLoaderMockedStatic
                .when(() -> EnhancedServiceLoader.load((RegisterCheckAuthHandler.class)))
                .thenReturn(null);

        MockedStatic<MultiRegistryFactory> multiRegistryFactoryMockedStatic =
                Mockito.mockStatic(MultiRegistryFactory.class);
        multiRegistryFactoryMockedStatic
                .when(MultiRegistryFactory::getInstances)
                .thenReturn(Collections.emptyList());

        XID.setIpAddress("127.0.0.1");
        XID.setPort(8093);

        nettyRemotingServer.init();

        multiRegistryFactoryMockedStatic.close();
        enhancedServiceLoaderMockedStatic.close();

        Field field = NettyRemotingServer.class.getDeclaredField("initialized");
        field.setAccessible(true);

        Assertions.assertTrue(((AtomicBoolean) field.get(nettyRemotingServer)).get());
    }

    @Test
    void waitsForRequestsRunningOnTheSubmittingThreadWhenThePoolIsSaturated() throws Exception {
        ThreadPoolExecutor workers = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.CallerRunsPolicy());
        NettyRemotingServer server = new NettyRemotingServer(workers);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch third = new CountDownLatch(1);
        CountDownLatch freeWorker = new CountDownLatch(1);
        CountDownLatch freeCaller = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        try {
            java.lang.reflect.Method register = NettyRemotingServer.class.getDeclaredMethod("registerProcessor");
            register.setAccessible(true);
            register.invoke(server);
            server.registerProcessor(
                    MessageType.TYPE_GLOBAL_BEGIN,
                    (ctx, msg) -> {
                        if (msg.getId() == 1) {
                            first.countDown();
                            Assertions.assertTrue(freeWorker.await(10, TimeUnit.SECONDS));
                        }
                        if (msg.getId() == 3) {
                            third.countDown();
                            Assertions.assertTrue(freeCaller.await(10, TimeUnit.SECONDS));
                        }
                        completed.incrementAndGet();
                    },
                    workers);
            ChannelHandlerContext ctx = Mockito.mock(ChannelHandlerContext.class);
            Mockito.when(ctx.channel()).thenReturn(Mockito.mock(Channel.class));
            server.processMessage(ctx, begin(1));
            Assertions.assertTrue(first.await(10, TimeUnit.SECONDS));
            server.processMessage(ctx, begin(2));
            Future<?> caller = callers.submit(() -> {
                server.processMessage(ctx, begin(3));
                return null;
            });
            Assertions.assertTrue(third.await(10, TimeUnit.SECONDS));
            CountDownLatch startingDrain = new CountDownLatch(1);
            Future<?> drain = callers.submit(() -> {
                startingDrain.countDown();
                server.drainRequests();
            });
            Assertions.assertTrue(startingDrain.await(10, TimeUnit.SECONDS));
            freeWorker.countDown();
            Assertions.assertThrows(TimeoutException.class, () -> drain.get(150, TimeUnit.MILLISECONDS));
            freeCaller.countDown();
            caller.get(10, TimeUnit.SECONDS);
            drain.get(10, TimeUnit.SECONDS);
            server.processMessage(ctx, begin(4));
            Assertions.assertEquals(3, completed.get());
        } finally {
            freeWorker.countDown();
            freeCaller.countDown();
            callers.shutdownNow();
            server.destroy();
        }
    }

    private static RpcMessage begin(int id) {
        RpcMessage msg = new RpcMessage();
        msg.setId(id);
        msg.setBody(new GlobalBeginRequest());
        return msg;
    }

    @Test
    public void testDestroyChannel() {
        Channel channel = Mockito.mock(Channel.class);
        nettyRemotingServer.destroyChannel("127.0.0.1:8091", channel);
        Mockito.verify(channel).close();
    }

    @Test
    public void destroy() {
        nettyRemotingServer.destroy();
        Assertions.assertTrue(nettyRemotingServer != null);
    }
}
