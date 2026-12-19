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
import io.netty.channel.ServerChannel;
import org.apache.seata.common.XID;
import org.apache.seata.core.rpc.netty.NettyRemotingServer;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.Server;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class AbstractTcShutdownTestSupport extends BaseSpringBootTest {

    @Autowired
    private Server server;

    NettyRemotingServer transport() {
        DefaultCoordinator coordinator = (DefaultCoordinator) ReflectionTestUtils.getField(server, "coordinator");
        NettyRemotingServer transport =
                (NettyRemotingServer) ReflectionTestUtils.getField(coordinator, "remotingServer");
        assertSame(coordinator, transport.getHandler());
        assertEquals(XID.getPort(), transport.getListenPort(), "the server must own this TC's transport");
        return transport;
    }

    Future<?> shutdownWithAcceptedChannel(ExecutorService closer, Channel acceptedChannel) throws InterruptedException {
        // The parent of an accepted server-side channel is the listener that accepted this specific peer.
        ServerChannel listener = assertInstanceOf(ServerChannel.class, acceptedChannel.parent());
        assertEquals(transport().getListenPort(), ((InetSocketAddress) listener.localAddress()).getPort());
        assertTrue(listener.isActive());
        Future<?> shutdown = closer.submit(server::destroy);
        assertTrue(listener.closeFuture().await(10, TimeUnit.SECONDS), "the TC listener must close during shutdown");
        return shutdown;
    }
}
