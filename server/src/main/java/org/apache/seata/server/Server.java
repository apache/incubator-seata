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
package org.apache.seata.server;

import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.apache.seata.common.XID;
import org.apache.seata.common.holder.ObjectHolder;
import org.apache.seata.common.thread.ThreadPoolExecutorFactory;
import org.apache.seata.common.util.NetUtil;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.common.util.UUIDGenerator;
import org.apache.seata.config.Configuration;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.core.rpc.Disposable;
import org.apache.seata.core.rpc.netty.NettyRemotingServer;
import org.apache.seata.core.rpc.netty.NettyServerConfig;
import org.apache.seata.server.controller.ConnectionPoolController;
import org.apache.seata.server.coordinator.DefaultCoordinator;
import org.apache.seata.server.instance.SeataInstanceStrategy;
import org.apache.seata.server.lock.LockerManagerFactory;
import org.apache.seata.server.metrics.MetricsManager;
import org.apache.seata.server.session.SessionHolder;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.seata.common.Constants.OBJECT_KEY_SPRING_APPLICATION_CONTEXT;
import static org.apache.seata.spring.boot.autoconfigure.StarterConstants.REGEX_SPLIT_CHAR;
import static org.apache.seata.spring.boot.autoconfigure.StarterConstants.REGISTRY_IGNORED_INTERFACES;
import static org.apache.seata.spring.boot.autoconfigure.StarterConstants.REGISTRY_PREFERRED_NETWORKS;

/**
 * The type Server.
 */
@Component("seataServer")
public class Server implements Disposable {

    private final AtomicReference<MetricsManager> metricsManager = new AtomicReference<>();
    private volatile DefaultCoordinator coordinator;

    @Resource
    SeataInstanceStrategy seataInstanceStrategy;

    @Resource
    private ConnectionPoolController connectionPoolController;

    /**
     * The entry point of application.
     *
     * @param args the input arguments
     */
    public void start(String[] args) {
        // initialize the parameter parser
        // Note that the parameter parser should always be the first line to execute.
        // Because, here we need to parse the parameters needed for startup.
        ParameterParser parameterParser = new ParameterParser(args);

        // fail fast when a host name is configured instead of an ip address literal,
        // so the xid always carries an unambiguous address
        // see https://github.com/apache/incubator-seata/issues/8158
        if (StringUtils.isNotBlank(parameterParser.getHost())) {
            requireIpLiteral(parameterParser.getHost());
        }

        MetricsManager metrics = MetricsManager.get();
        metrics.init();
        metricsManager.set(metrics);
        ServerRunner.addDisposable(this);

        ThreadPoolExecutor workingThreads = ThreadPoolExecutorFactory.newThreadPoolExecutor(
                "ServerHandlerThread",
                NettyServerConfig.getMinServerPoolSize(),
                NettyServerConfig.getMaxServerPoolSize(),
                NettyServerConfig.getKeepAliveTime(),
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(NettyServerConfig.getMaxTaskQueueSize()),
                new ThreadPoolExecutor.CallerRunsPolicy());

        // 127.0.0.1 and 0.0.0.0 are not valid here.
        if (NetUtil.isValidIp(parameterParser.getHost(), false)) {
            XID.setIpAddress(parameterParser.getHost());
        } else {
            // Get preferred network patterns from configuration (regex or prefix match)
            // Used to select specific network interfaces when multiple are available
            String preferredNetworks = getRegistryConfig(REGISTRY_PREFERRED_NETWORKS);

            // Get ignored interface patterns from configuration (regex supported)
            // Useful for filtering out virtual interfaces like VMware, VirtualBox, Docker, etc.
            // Example: "VMware.*,VirtualBox.*,bridge.*,docker.*,veth.*"
            String ignoredInterfaces = getRegistryConfig(REGISTRY_IGNORED_INTERFACES);
            String[] ignoredInterfacesSplit = null;
            if (ignoredInterfaces != null) {
                ignoredInterfacesSplit = ignoredInterfaces.split(",");
            }

            // Get local IP address with interface filtering
            // Priority: ignored interfaces filter -> preferred networks match -> first valid IP
            if (StringUtils.isNotBlank(preferredNetworks)) {
                XID.setIpAddress(NetUtil.getIgnoredInterfacesLocalIp(
                        ignoredInterfacesSplit, preferredNetworks.split(REGEX_SPLIT_CHAR)));
            } else {
                XID.setIpAddress(NetUtil.getIgnoredInterfacesLocalIp(ignoredInterfacesSplit));
            }
        }
        NettyRemotingServer nettyRemotingServer = new NettyRemotingServer(workingThreads);
        XID.setPort(nettyRemotingServer.getListenPort());
        UUIDGenerator.init(parameterParser.getServerNode());
        ConfigurableListableBeanFactory beanFactory = ((ConfigurableApplicationContext)
                        ObjectHolder.INSTANCE.getObject(OBJECT_KEY_SPRING_APPLICATION_CONTEXT))
                .getBeanFactory();
        DefaultCoordinator coordinator = DefaultCoordinator.getInstance(nettyRemotingServer);
        if (coordinator instanceof ApplicationListener) {
            beanFactory.registerSingleton(NettyRemotingServer.class.getName(), nettyRemotingServer);
            beanFactory.registerSingleton(DefaultCoordinator.class.getName(), coordinator);
            ((ConfigurableApplicationContext) ObjectHolder.INSTANCE.getObject(OBJECT_KEY_SPRING_APPLICATION_CONTEXT))
                    .addApplicationListener((ApplicationListener<?>) coordinator);
        }
        // log store mode : file, db, redis
        SessionHolder.init();
        LockerManagerFactory.init();
        this.coordinator = coordinator;
        coordinator.init();
        nettyRemotingServer.setHandler(coordinator);
        Optional.ofNullable(seataInstanceStrategy).ifPresent(SeataInstanceStrategy::init);
        nettyRemotingServer.init();
        connectionPoolController.setNettyRemotingServer(nettyRemotingServer);
    }

    // Spring also disposes this bean if an earlier ServerRunner callback fails.
    @PreDestroy
    @Override
    public void destroy() {
        MetricsManager initializedMetrics = metricsManager.getAndSet(null);
        if (initializedMetrics == null) {
            return;
        }
        DefaultCoordinator initializedCoordinator = coordinator;
        coordinator = null;
        try {
            if (initializedCoordinator != null) {
                initializedCoordinator.destroy();
            }
        } finally {
            initializedMetrics.destroy();
        }
    }

    static String getRegistryConfig(String dataId) {
        Configuration registryConfiguration = ConfigurationFactory.CURRENT_FILE_INSTANCE;
        if (registryConfiguration != null) {
            String config = registryConfiguration.getConfig(dataId);
            if (config != null) {
                return config;
            }
        }
        return ConfigurationFactory.getInstance().getConfig(dataId);
    }

    /**
     * Ensure the configured host is an ipv4/ipv6 address literal.
     *
     * <p>The xid generated from the configured host must stay stable and
     * unambiguous, so host names are rejected at deploy time instead of
     * being resolved to an ip at startup. See
     * <a href="https://github.com/apache/incubator-seata/issues/8158">#8158</a>.
     *
     * @param host the host configured through --host or the SEATA_IP environment variable
     */
    static void requireIpLiteral(String host) {
        if (!NetUtil.isValidIPv4(host) && !NetUtil.isValidIPv6(host)) {
            throw new IllegalArgumentException("SEATA_IP must be an IP address literal; got \"" + host
                    + "\". Resolve the host name at deploy time and pass the IP.");
        }
    }
}
