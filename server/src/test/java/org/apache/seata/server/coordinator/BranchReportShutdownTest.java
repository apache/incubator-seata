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
import org.apache.seata.common.Constants;
import org.apache.seata.common.XID;
import org.apache.seata.core.model.BranchStatus;
import org.apache.seata.core.model.BranchType;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.protocol.MergedWarpMessage;
import org.apache.seata.core.protocol.ProtocolConstants;
import org.apache.seata.core.protocol.RegisterRMRequest;
import org.apache.seata.core.protocol.RegisterRMResponse;
import org.apache.seata.core.protocol.RegisterTMRequest;
import org.apache.seata.core.protocol.RegisterTMResponse;
import org.apache.seata.core.protocol.ResultCode;
import org.apache.seata.core.protocol.RpcMessage;
import org.apache.seata.core.protocol.transaction.BranchRegisterRequest;
import org.apache.seata.core.protocol.transaction.BranchRegisterResponse;
import org.apache.seata.core.protocol.transaction.BranchReportRequest;
import org.apache.seata.core.protocol.transaction.BranchReportResponse;
import org.apache.seata.core.protocol.transaction.BranchRollbackRequest;
import org.apache.seata.core.protocol.transaction.BranchRollbackResponse;
import org.apache.seata.core.protocol.transaction.GlobalBeginRequest;
import org.apache.seata.core.protocol.transaction.GlobalBeginResponse;
import org.apache.seata.core.protocol.transaction.GlobalRollbackRequest;
import org.apache.seata.core.protocol.transaction.GlobalRollbackResponse;
import org.apache.seata.core.rpc.netty.NettyClientBootstrap;
import org.apache.seata.core.rpc.netty.NettyClientConfig;
import org.apache.seata.core.rpc.netty.NettyPoolKey.TransactionRole;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.Server;
import org.apache.seata.server.session.SessionHolder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@TestPropertySource(properties = "seata.metrics.enabled=false")
class BranchReportShutdownTest extends BaseSpringBootTest {
    @Autowired
    private Server server;

    @Test
    void acceptsBranchReportNeededToCompleteAnInFlightRollback() throws Exception {
        String app = "saga-shutdown";
        String group = "shutdown-test";
        String resource = app + "#" + group;
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", XID.getPort());
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try (Peer tm = new Peer(address, TransactionRole.TMROLE);
                Peer rm = new Peer(address, TransactionRole.RMROLE)) {
            tm.request(1, new RegisterTMRequest(app, group));
            assertTrue(assertInstanceOf(RegisterTMResponse.class, tm.take().getBody())
                    .isIdentified());
            RegisterRMRequest registerRM = new RegisterRMRequest(app, group);
            registerRM.setResourceIds(resource);
            rm.request(2, registerRM);
            assertTrue(assertInstanceOf(RegisterRMResponse.class, rm.take().getBody())
                    .isIdentified());

            GlobalBeginRequest begin = new GlobalBeginRequest();
            begin.setTransactionName(Constants.SAGA_TRANS_NAME_PREFIX + "shutdown");
            begin.setTimeout(60000);
            tm.request(3, begin);
            String xid = assertInstanceOf(GlobalBeginResponse.class, tm.take().getBody())
                    .getXid();
            assertNotNull(xid);
            BranchRegisterRequest register = new BranchRegisterRequest();
            register.setBranchType(BranchType.SAGA);
            register.setXid(xid);
            register.setResourceId(resource);
            rm.request(4, register);
            BranchRegisterResponse registered =
                    assertInstanceOf(BranchRegisterResponse.class, rm.take().getBody());
            assertEquals(ResultCode.Success, registered.getResultCode());

            GlobalRollbackRequest rollback = new GlobalRollbackRequest();
            rollback.setXid(xid);
            tm.request(5, rollback);
            RpcMessage pending = rm.take();
            BranchRollbackRequest pendingRollback = assertInstanceOf(BranchRollbackRequest.class, pending.getBody());
            Future<?> shutdown = closer.submit(server::destroy);
            awaitListenerClosed(address);

            // A Saga RM can report the compensated state before returning the phase-two response.
            BranchReportRequest report = new BranchReportRequest();
            report.setBranchType(BranchType.SAGA);
            report.setXid(xid);
            report.setBranchId(registered.getBranchId());
            report.setStatus(BranchStatus.PhaseTwo_Rollbacked);
            // RM batching is enabled by default, even when there is only one report.
            MergedWarpMessage batch = new MergedWarpMessage();
            batch.msgs.add(report);
            batch.msgIds.add(6);
            rm.send(7, ProtocolConstants.MSGTYPE_RESQUEST_ONEWAY, batch);
            assertEquals(
                    ResultCode.Success,
                    assertInstanceOf(BranchReportResponse.class, rm.take().getBody())
                            .getResultCode());
            assertEquals(
                    BranchStatus.PhaseTwo_Rollbacked,
                    SessionHolder.findGlobalSession(xid, true)
                            .getBranch(registered.getBranchId())
                            .getStatus());
            assertFalse(shutdown.isDone());

            BranchRollbackResponse result = new BranchRollbackResponse();
            result.setResultCode(ResultCode.Success);
            result.setBranchId(pendingRollback.getBranchId());
            result.setXid(xid);
            result.setBranchStatus(BranchStatus.PhaseTwo_Rollbacked);
            rm.send(pending.getId(), ProtocolConstants.MSGTYPE_RESPONSE, result);
            assertEquals(
                    GlobalStatus.Rollbacked,
                    assertInstanceOf(GlobalRollbackResponse.class, tm.take().getBody())
                            .getGlobalStatus());
            shutdown.get(30, TimeUnit.SECONDS);
        } finally {
            closer.shutdownNow();
        }
    }

    private static void awaitListenerClosed(InetSocketAddress address) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(address, 1000);
            } catch (ConnectException expected) {
                return;
            } catch (SocketException resetDuringClose) {
                // A pending TCP handshake can be reset before a new connection is refused.
            }
            Thread.sleep(10);
        }
        fail("TC listener remained open during shutdown");
    }

    private static class Peer implements AutoCloseable {
        private final BlockingQueue<RpcMessage> received = new LinkedBlockingQueue<>();
        private final NettyClientBootstrap client;
        private final Channel channel;

        Peer(InetSocketAddress address, TransactionRole role) {
            NettyClientConfig config = new NettyClientConfig() {
                @Override
                public boolean getEnableClientSharedEventLoop() {
                    return false;
                }
            };
            client = new NettyClientBootstrap(config, role);
            client.setChannelHandlers(new SimpleChannelInboundHandler<RpcMessage>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, RpcMessage message) {
                    received.add(message);
                }
            });
            client.start();
            channel = client.getNewChannel(address);
        }

        void request(int id, Object body) {
            send(id, ProtocolConstants.MSGTYPE_RESQUEST_SYNC, body);
        }

        void send(int id, byte type, Object body) {
            RpcMessage message = new RpcMessage();
            message.setId(id);
            message.setCodec(ProtocolConstants.CONFIGURED_CODEC);
            message.setCompressor(ProtocolConstants.CONFIGURED_COMPRESSOR);
            message.setMessageType(type);
            message.setBody(body);
            channel.writeAndFlush(message).syncUninterruptibly();
        }

        RpcMessage take() throws InterruptedException {
            RpcMessage message = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "expected a TC message on the existing channel");
            return message;
        }

        @Override
        public void close() {
            client.shutdown();
        }
    }
}
