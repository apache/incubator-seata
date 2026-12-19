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

import com.google.common.util.concurrent.Uninterruptibles;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.XID;
import org.apache.seata.common.metadata.Instance;
import org.apache.seata.common.metadata.Node;
import org.apache.seata.common.thread.NamedThreadFactory;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.core.protocol.detector.Http2Detector;
import org.apache.seata.core.protocol.detector.HttpDetector;
import org.apache.seata.core.protocol.detector.ProtocolDetector;
import org.apache.seata.core.protocol.detector.SeataDetector;
import org.apache.seata.core.rpc.RemotingBootstrap;
import org.apache.seata.discovery.registry.MultiRegistryFactory;
import org.apache.seata.discovery.registry.RegistryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.apache.seata.common.DefaultValues.SERVICE_DEFAULT_PORT;

/**
 * Rpc server bootstrap.
 *
 * @since 1.1.0
 */
public class NettyServerBootstrap implements RemotingBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger(NettyServerBootstrap.class);
    private final ServerBootstrap serverBootstrap = new ServerBootstrap();
    private final EventLoopGroup eventLoopGroupWorker;
    private final EventLoopGroup eventLoopGroupBoss;
    private final NettyServerConfig nettyServerConfig;
    private ChannelHandler[] channelHandlers;
    private int listenPort;
    private Channel listeningChannel;
    private volatile boolean stopped;
    private final List<RegistryService<?>> attemptedRegistries = new ArrayList<>();
    private boolean initialized;

    public NettyServerBootstrap(NettyServerConfig nettyServerConfig) {
        this.nettyServerConfig = nettyServerConfig;
        if (NettyServerConfig.enableEpoll()) {
            this.eventLoopGroupBoss = new MultiThreadIoEventLoopGroup(
                    nettyServerConfig.getBossThreadSize(),
                    new NamedThreadFactory(
                            nettyServerConfig.getBossThreadPrefix(), nettyServerConfig.getBossThreadSize(), false),
                    EpollIoHandler.newFactory());
            this.eventLoopGroupWorker = new MultiThreadIoEventLoopGroup(
                    nettyServerConfig.getServerWorkerThreads(),
                    new NamedThreadFactory(
                            nettyServerConfig.getWorkerThreadPrefix(),
                            nettyServerConfig.getServerWorkerThreads(),
                            false),
                    EpollIoHandler.newFactory());
        } else {
            this.eventLoopGroupBoss = new MultiThreadIoEventLoopGroup(
                    nettyServerConfig.getBossThreadSize(),
                    new NamedThreadFactory(
                            nettyServerConfig.getBossThreadPrefix(), nettyServerConfig.getBossThreadSize(), false),
                    NioIoHandler.newFactory());
            this.eventLoopGroupWorker = new MultiThreadIoEventLoopGroup(
                    nettyServerConfig.getServerWorkerThreads(),
                    new NamedThreadFactory(
                            nettyServerConfig.getWorkerThreadPrefix(),
                            nettyServerConfig.getServerWorkerThreads(),
                            false),
                    NioIoHandler.newFactory());
        }

        if (nettyServerConfig.getServerListenPort() > 0) {
            setListenPort(nettyServerConfig.getServerListenPort());
        }
    }

    /**
     * Sets channel handlers.
     *
     * @param handlers the handlers
     */
    protected void setChannelHandlers(final ChannelHandler... handlers) {
        if (handlers != null) {
            channelHandlers = handlers;
        }
    }

    protected ChannelHandler[] getChannelHandlers() {
        return channelHandlers;
    }

    /**
     * Add channel pipeline last.
     *
     * @param channel  the channel
     * @param handlers the handlers
     */
    private void addChannelPipelineLast(Channel channel, ChannelHandler... handlers) {
        if (channel != null && handlers != null) {
            channel.pipeline().addLast(handlers);
        }
    }

    /**
     * use for mock
     *
     * @param listenPort the listen port
     */
    public void setListenPort(int listenPort) {
        if (listenPort <= 0) {
            throw new IllegalArgumentException("listen port: " + listenPort + " is invalid!");
        }
        this.listenPort = listenPort;
    }

    /**
     * Gets listen port.
     *
     * @return the listen port
     */
    public int getListenPort() {
        if (listenPort != 0) {
            return listenPort;
        }
        String strPort = ConfigurationFactory.getInstance().getConfig(ConfigurationKeys.SERVER_SERVICE_PORT_CAMEL);
        if (strPort == null) {
            listenPort = SERVICE_DEFAULT_PORT;
            return listenPort;
        }
        int port = 0;
        try {
            port = Integer.parseInt(strPort);
        } catch (NumberFormatException exx) {
            LOGGER.error("server service port set error:{}", exx.getMessage());
        }
        if (port <= 0) {
            LOGGER.error("listen port: {} is invalid, will use default port:{}", port, SERVICE_DEFAULT_PORT);
            port = SERVICE_DEFAULT_PORT;
        }
        listenPort = port;
        return port;
    }

    @Override
    public void start() {
        int port = getListenPort();
        this.serverBootstrap
                .group(this.eventLoopGroupBoss, this.eventLoopGroupWorker)
                .channel(NettyServerConfig.SERVER_CHANNEL_CLAZZ)
                .option(ChannelOption.SO_BACKLOG, nettyServerConfig.getSoBackLogSize())
                .option(ChannelOption.SO_REUSEADDR, true)
                .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.SO_SNDBUF, nettyServerConfig.getServerSocketSendBufSize())
                .childOption(ChannelOption.SO_RCVBUF, nettyServerConfig.getServerSocketResvBufSize())
                .childOption(
                        ChannelOption.WRITE_BUFFER_WATER_MARK,
                        new WriteBufferWaterMark(
                                nettyServerConfig.getWriteBufferLowWaterMark(),
                                nettyServerConfig.getWriteBufferHighWaterMark()))
                .localAddress(new InetSocketAddress(port))
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new IdleStateHandler(nettyServerConfig.getChannelMaxReadIdleSeconds(), 0, 0))
                                .addLast(new ProtocolDetectHandler(new ProtocolDetector[] {
                                    new Http2Detector(getChannelHandlers()),
                                    new SeataDetector(getChannelHandlers()),
                                    new HttpDetector()
                                }));
                    }
                });

        try {
            synchronized (this) {
                if (stopped) {
                    return;
                }
                ChannelFuture binding = this.serverBootstrap.bind(port);
                listeningChannel = binding.channel();
                binding.sync();
            }
            LOGGER.info("Server started, service listen port: {}", getListenPort());
            Instance instance = Instance.getInstance();
            // Lines 177-180 are just for compatibility with test cases
            if (instance.getTransaction() == null) {
                Instance.getInstance().setTransaction(new Node.Endpoint(XID.getIpAddress(), XID.getPort(), "netty"));
            }
            registerServices();
        } catch (SocketException se) {
            throw new RuntimeException("Server start failed, the listen port: " + getListenPort(), se);
        } catch (Exception exx) {
            throw new RuntimeException("Server start failed", exx);
        }
    }

    private void registerServices() throws Exception {
        synchronized (attemptedRegistries) {
            try {
                for (RegistryService<?> registry : MultiRegistryFactory.getInstances()) {
                    if (stopped) {
                        break;
                    }
                    attemptedRegistries.add(registry);
                    registry.register(Instance.getInstance());
                }
                initialized = true;
            } catch (Exception failure) {
                stopAcceptingConnections();
                // A registry can apply a registration before its acknowledgement fails to reach the TC.
                closeRegistries();
                throw failure;
            }
        }
    }

    synchronized void stopAcceptingConnections() {
        stopped = true;
        if (listeningChannel == null) {
            return;
        }
        // Closing the listening socket leaves the accepted RM/TM channels and their event loops running.
        listeningChannel.close().syncUninterruptibly();
        listeningChannel = null;
    }

    @Override
    public void shutdown() {
        stopAcceptingConnections();
        try {
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("Shutting server down, the listen port: {}", getListenPort());
            }
            boolean waitForTransport;
            synchronized (attemptedRegistries) {
                waitForTransport = initialized;
                initialized = false;
                closeRegistries();
            }
            if (waitForTransport) {
                // wait a few seconds for server transport
                Uninterruptibles.sleepUninterruptibly(nettyServerConfig.getServerShutdownWaitTime(), TimeUnit.SECONDS);
            }
        } catch (Exception exx) {
            LOGGER.error("shutdown execute error: {}", exx.getMessage(), exx);
        } finally {
            this.eventLoopGroupBoss.shutdownGracefully();
            this.eventLoopGroupWorker.shutdownGracefully();
        }
    }

    private void closeRegistries() {
        for (RegistryService<?> registryService : attemptedRegistries) {
            try {
                registryService.unregister(Instance.getInstance());
            } catch (Exception ex) {
                LOGGER.error(
                        "Failed to unregister TC from {}",
                        registryService.getClass().getName(),
                        ex);
            }
            try {
                registryService.close();
            } catch (Exception ex) {
                LOGGER.error(
                        "Failed to close registry {}",
                        registryService.getClass().getName(),
                        ex);
            }
        }
        attemptedRegistries.clear();
    }
}
