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

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.protocol.HeartbeatMessage;
import org.apache.seata.core.protocol.MessageType;
import org.apache.seata.core.protocol.ProtocolConstants;
import org.apache.seata.core.protocol.RegisterTMRequest;
import org.apache.seata.core.protocol.RpcMessage;
import org.apache.seata.core.protocol.transaction.GlobalStatusRequest;
import org.apache.seata.core.protocol.transaction.GlobalStatusResponse;
import org.apache.seata.core.rpc.netty.NettyClientBootstrap;
import org.apache.seata.core.rpc.netty.NettyClientConfig;
import org.apache.seata.core.rpc.netty.NettyPoolKey;
import org.apache.seata.core.rpc.netty.NettyRemotingServer;
import org.apache.seata.core.rpc.processor.Pair;
import org.apache.seata.core.rpc.processor.RemotingProcessor;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.Server;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InboundRequestShutdownTest extends BaseSpringBootTest {
    @Autowired
    private Server server;

    @Test
    void drainsActiveAndQueuedTransactionsBeforeClosingStoreAndConnections() throws Exception {
        NettyRemotingServer transport =
                (NettyRemotingServer) ReflectionTestUtils.getField(DefaultCoordinator.getInstance(), "remotingServer");
        ThreadPoolExecutor pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(transport, "messageExecutor");
        @SuppressWarnings("unchecked")
        Map<Integer, Pair<RemotingProcessor, ExecutorService>> processors =
                (Map<Integer, Pair<RemotingProcessor, ExecutorService>>)
                        ReflectionTestUtils.getField(transport, "processorTable");
        RemotingProcessor processor =
                processors.get((int) MessageType.TYPE_GLOBAL_STATUS).getFirst();
        pool.setCorePoolSize(1);
        pool.setMaximumPoolSize(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger handled = new AtomicInteger();
        transport.registerProcessor(
                MessageType.TYPE_GLOBAL_STATUS,
                (ctx, request) -> {
                    entered.countDown();
                    assertTrue(release.await(30, TimeUnit.SECONDS));
                    handled.incrementAndGet();
                    processor.process(ctx, request);
                },
                pool);

        BlockingQueue<RpcMessage> responses = new LinkedBlockingQueue<>();
        NettyClientConfig config = new NettyClientConfig() {
            @Override
            public boolean getEnableClientSharedEventLoop() {
                return false;
            }
        };
        NettyClientBootstrap client = new NettyClientBootstrap(config, NettyPoolKey.TransactionRole.TMROLE);
        client.setChannelHandlers(new SimpleChannelInboundHandler<RpcMessage>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, RpcMessage response) {
                responses.add(response);
            }
        });
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try {
            client.start();
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", transport.getListenPort());
            Channel tm = client.getNewChannel(address);
            send(tm, 1, new RegisterTMRequest("inbound-shutdown", "shutdown-test"));
            assertEquals(1, take(responses).getId());

            GlobalStatusRequest request = new GlobalStatusRequest();
            request.setXid("127.0.0.1:8091:12345");
            send(tm, 2, request);
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            send(tm, 3, request);
            // A heartbeat on the same connection is dispatched inline, after the second request enters the queue.
            send(tm, 4, HeartbeatMessage.PING);
            assertEquals(4, take(responses).getId());
            assertEquals(1, pool.getQueue().size());

            Future<?> shutdown = closer.submit(server::destroy);
            awaitListenerClosed(address);
            send(tm, 5, request);
            send(tm, 6, HeartbeatMessage.PING);
            assertEquals(6, take(responses).getId());
            assertFalse(shutdown.isDone());

            release.countDown();
            for (int id = 2; id <= 3; id++) {
                RpcMessage response = take(responses);
                assertEquals(id, response.getId());
                // DefaultCore.getStatus reads the live session store before replying.
                assertEquals(GlobalStatus.Finished, ((GlobalStatusResponse) response.getBody()).getGlobalStatus());
            }
            shutdown.get(30, TimeUnit.SECONDS);
            assertEquals(2, handled.get());
            assertTrue(tm.closeFuture().await(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            closer.shutdownNow();
            client.shutdown();
        }
    }

    private static void awaitListenerClosed(InetSocketAddress address) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(address, 2000);
            } catch (ConnectException closed) {
                return;
            } catch (SocketException closing) {
                // A connection racing the listener close can be reset. Retry until a new connection is refused.
            }
            Thread.sleep(10);
        }
        throw new AssertionError("TC still accepts new connections");
    }

    private static RpcMessage take(BlockingQueue<RpcMessage> responses) throws InterruptedException {
        RpcMessage response = responses.poll(10, TimeUnit.SECONDS);
        assertNotNull(response, "expected a reply on the existing TM connection");
        return response;
    }

    private static void send(Channel channel, int id, Object body) {
        RpcMessage request = new RpcMessage();
        request.setId(id);
        request.setCodec(ProtocolConstants.CONFIGURED_CODEC);
        request.setCompressor(ProtocolConstants.CONFIGURED_COMPRESSOR);
        request.setMessageType(
                body == HeartbeatMessage.PING
                        ? ProtocolConstants.MSGTYPE_HEARTBEAT_REQUEST
                        : ProtocolConstants.MSGTYPE_RESQUEST_SYNC);
        request.setBody(body);
        channel.writeAndFlush(request).syncUninterruptibly();
    }
}
