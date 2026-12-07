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
import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.Constants;
import org.apache.seata.common.DefaultValues;
import org.apache.seata.common.exception.FrameworkException;
import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.common.util.NetUtil;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.core.protocol.IncompatibleVersionException;
import org.apache.seata.core.protocol.RegisterRMRequest;
import org.apache.seata.core.protocol.RegisterTMRequest;
import org.apache.seata.core.rpc.RpcContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The type channel manager.
 *
 */
public class ChannelManager {

    private static final int MAX_CLIENT_VERSION_LENGTH = 128;
    private static final Logger LOGGER = LoggerFactory.getLogger(ChannelManager.class);
    private static final ConcurrentMap<Channel, RpcContext> IDENTIFIED_CHANNELS = new ConcurrentHashMap<>();

    /**
     * resourceId -> applicationId -> ip -> port -> RpcContext
     */
    private static final ConcurrentMap<
                    String, ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>>>
            RM_CHANNELS = new ConcurrentHashMap<>();

    /**
     * ip+appname,port
     */
    private static final ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> TM_CHANNELS =
            new ConcurrentHashMap<>();

    /**
     * Is registered boolean.
     *
     * @param channel the channel
     * @return the boolean
     */
    public static boolean isRegistered(Channel channel) {
        return IDENTIFIED_CHANNELS.containsKey(channel);
    }

    /**
     * Gets get role from channel.
     *
     * @param channel the channel
     * @return the get role from channel
     */
    public static NettyPoolKey.TransactionRole getRoleFromChannel(Channel channel) {
        RpcContext context = IDENTIFIED_CHANNELS.get(channel);
        if (context != null) {
            return context.getClientRole();
        }
        return null;
    }

    /**
     * Gets get context from identified.
     *
     * @param channel the channel
     * @return the get context from identified
     */
    public static RpcContext getContextFromIdentified(Channel channel) {
        return IDENTIFIED_CHANNELS.get(channel);
    }

    private static String buildClientId(String applicationId, Channel channel) {
        return applicationId + Constants.CLIENT_ID_SPLIT_CHAR + ChannelUtil.getAddressFromChannel(channel);
    }

    private static String[] readClientId(String clientId) {
        int i = clientId.indexOf(Constants.CLIENT_ID_SPLIT_CHAR);
        String[] clientIdInfo = null;
        if (i > -1) {
            String applicationId = clientId.substring(0, i);
            String[] ipPortStr = NetUtil.splitIPPortStr(clientId.substring(i + 1));
            if (null != ipPortStr && ipPortStr.length == 2) {
                clientIdInfo = new String[] {applicationId, ipPortStr[0], ipPortStr[1]};
            }
        }
        return clientIdInfo;
    }

    private static RpcContext buildChannelHolder(
            NettyPoolKey.TransactionRole clientRole,
            String version,
            String applicationId,
            String txServiceGroup,
            Set<String> resources,
            Channel channel) {
        RpcContext holder = new RpcContext();
        holder.setClientRole(clientRole);
        holder.setVersion(version);
        holder.setClientId(buildClientId(applicationId, channel));
        holder.setApplicationId(applicationId);
        holder.setTransactionServiceGroup(txServiceGroup);
        holder.addResources(resources);
        holder.setChannel(channel);
        return holder;
    }

    /**
     * Register tm channel.
     *
     * @param request the request
     * @param channel the channel
     * @throws IncompatibleVersionException the incompatible version exception
     */
    public static void registerTMChannel(RegisterTMRequest request, Channel channel)
            throws IncompatibleVersionException {
        validateClientVersion(request.getVersion());
        RpcContext rpcContext = buildChannelHolder(
                NettyPoolKey.TransactionRole.TMROLE,
                request.getVersion(),
                request.getApplicationId(),
                request.getTransactionServiceGroup(),
                null,
                channel);
        rpcContext.holdInIdentifiedChannels(IDENTIFIED_CHANNELS);
        String clientIdentified = rpcContext.getApplicationId()
                + Constants.CLIENT_ID_SPLIT_CHAR
                + ChannelUtil.getClientIpFromChannel(channel);
        ConcurrentMap<Integer, RpcContext> clientIdentifiedMap =
                CollectionUtils.computeIfAbsent(TM_CHANNELS, clientIdentified, key -> new ConcurrentHashMap<>());
        rpcContext.holdInClientChannels(clientIdentifiedMap);
    }

    /**
     * Register rm channel.
     *
     * @param resourceManagerRequest the resource manager request
     * @param channel                the channel
     * @throws IncompatibleVersionException the incompatible  version exception
     */
    public static void registerRMChannel(RegisterRMRequest resourceManagerRequest, Channel channel)
            throws IncompatibleVersionException {
        validateClientVersion(resourceManagerRequest.getVersion());
        Set<String> dbkeySet = dbKeytoSet(resourceManagerRequest.getResourceIds());
        RpcContext rpcContext;
        if (!IDENTIFIED_CHANNELS.containsKey(channel)) {
            rpcContext = buildChannelHolder(
                    NettyPoolKey.TransactionRole.RMROLE,
                    resourceManagerRequest.getVersion(),
                    resourceManagerRequest.getApplicationId(),
                    resourceManagerRequest.getTransactionServiceGroup(),
                    dbkeySet,
                    channel);
            rpcContext.holdInIdentifiedChannels(IDENTIFIED_CHANNELS);
        } else {
            rpcContext = IDENTIFIED_CHANNELS.get(channel);
            rpcContext.addResources(dbkeySet);
        }
        if (dbkeySet == null || dbkeySet.isEmpty()) {
            return;
        }
        String applicationId = resourceManagerRequest.getApplicationId();
        String clientIp = ChannelUtil.getClientIpFromChannel(channel);
        Map<String, ConcurrentMap<Integer, RpcContext>> registered = new HashMap<>();
        for (String resourceId : dbkeySet) {
            ConcurrentMap<Integer, RpcContext> portMap = CollectionUtils.computeIfAbsent(
                            RM_CHANNELS, resourceId, key -> new ConcurrentHashMap<>())
                    .computeIfAbsent(applicationId, key -> new ConcurrentHashMap<>())
                    .computeIfAbsent(clientIp, key -> new ConcurrentHashMap<>());

            rpcContext.holdInResourceManagerChannels(resourceId, portMap);
            registered.put(resourceId, portMap);
        }
        updateChannelsResource(registered, clientIp, applicationId);
    }

    private static void validateClientVersion(String version) throws IncompatibleVersionException {
        if (version == null || version.length() > MAX_CLIENT_VERSION_LENGTH) {
            throw new IncompatibleVersionException(
                    "Client version must be present and at most " + MAX_CLIENT_VERSION_LENGTH + " characters long");
        }
    }

    /**
     * Unregister rm channel for the specified resource ids.
     *
     * @param channel     the channel
     * @param resourceIds the resource ids to unregister
     */
    public static boolean unregisterRMChannel(Channel channel, Set<String> resourceIds) {
        RpcContext rpcContext = IDENTIFIED_CHANNELS.get(channel);
        if (rpcContext == null) {
            return false;
        }
        String applicationId = rpcContext.getApplicationId();
        String clientIp = ChannelUtil.getClientIpFromChannel(channel);
        Integer clientPort = ChannelUtil.getClientPortFromChannel(channel);

        for (String resourceId : resourceIds) {
            ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>> applicationIdMap =
                    RM_CHANNELS.get(resourceId);
            if (applicationIdMap == null) {
                continue;
            }
            ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> ipMap = applicationIdMap.get(applicationId);
            if (ipMap == null) {
                continue;
            }
            ConcurrentMap<Integer, RpcContext> portMap = ipMap.get(clientIp);
            if (portMap != null) {
                portMap.remove(clientPort);
                if (portMap.isEmpty()) {
                    ipMap.remove(clientIp, portMap);
                }
            }
            if (ipMap.isEmpty()) {
                applicationIdMap.remove(applicationId, ipMap);
            }
            if (applicationIdMap.isEmpty()) {
                RM_CHANNELS.remove(resourceId, applicationIdMap);
            }
            rpcContext.removeResource(resourceId);
        }

        if (rpcContext.getResourceSets() == null || rpcContext.getResourceSets().isEmpty()) {
            IDENTIFIED_CHANNELS.remove(channel);
        }
        return true;
    }

    private static void updateChannelsResource(
            Map<String, ConcurrentMap<Integer, RpcContext>> registered, String clientIp, String applicationId) {
        // Collect the peer ports once for the entire registration batch.
        Map<Integer, RpcContext> peers = new HashMap<>();
        for (ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>> applications :
                RM_CHANNELS.values()) {
            ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> addresses = applications.get(applicationId);
            if (addresses != null) {
                ConcurrentMap<Integer, RpcContext> ports = addresses.get(clientIp);
                if (ports != null) {
                    ports.forEach(peers::putIfAbsent);
                }
            }
        }
        registered.forEach((resourceId, ports) -> peers.forEach((port, peer) -> {
            if (ports.putIfAbsent(port, peer) == null) {
                peer.holdInResourceManagerChannels(resourceId, port);
            }
        }));
    }

    private static class RegistrationLimits {
        static final int MAX_COUNT = ConfigurationFactory.getInstance()
                .getInt(
                        ConfigurationKeys.MAX_RM_REGISTRATION_RESOURCES,
                        DefaultValues.DEFAULT_MAX_RM_REGISTRATION_RESOURCES);
        static final int MAX_LENGTH = ConfigurationFactory.getInstance()
                .getInt(ConfigurationKeys.MAX_RM_REGISTRATION_LENGTH, DefaultValues.DEFAULT_MAX_RM_REGISTRATION_LENGTH);
    }

    private static Set<String> dbKeytoSet(String dbkey) {
        if (StringUtils.isNullOrEmpty(dbkey)) {
            return null;
        }
        if (dbkey.length() > RegistrationLimits.MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "Resource ID list exceeds " + RegistrationLimits.MAX_LENGTH + " characters");
        }
        int count = 1;
        for (int i = dbkey.indexOf(Constants.DBKEYS_SPLIT_CHAR);
                i >= 0;
                i = dbkey.indexOf(Constants.DBKEYS_SPLIT_CHAR, i + 1)) {
            if (++count > RegistrationLimits.MAX_COUNT) {
                throw new IllegalArgumentException(
                        "Registration exceeds " + RegistrationLimits.MAX_COUNT + " resource IDs");
            }
        }
        return new HashSet<>(Arrays.asList(dbkey.split(Constants.DBKEYS_SPLIT_CHAR)));
    }

    /**
     * Release rpc context.
     *
     * @param channel the channel
     */
    public static void releaseRpcContext(Channel channel) {
        RpcContext rpcContext = getContextFromIdentified(channel);
        if (rpcContext != null) {
            rpcContext.release();
        }
    }

    /**
     * Remove a closed channel from the identified channels, only if it is still bound to the given context.
     *
     * @param channel    the closed channel
     * @param rpcContext the context the channel was bound to when it was closed
     */
    static void removeIdentifiedChannel(Channel channel, RpcContext rpcContext) {
        IDENTIFIED_CHANNELS.remove(channel, rpcContext);
    }

    /**
     * Release a closed channel and remove it from the identified channels at once. Used when the channel was
     * registered after it had closed, so the disconnect handling found nothing to clean up.
     *
     * @param channel the closed channel
     */
    public static void removeClosedChannel(Channel channel) {
        RpcContext rpcContext = getContextFromIdentified(channel);
        if (rpcContext != null) {
            rpcContext.release();
            removeIdentifiedChannel(channel, rpcContext);
        }
    }

    /**
     * Gets get same income client channel.
     *
     * @param channel the channel
     * @return the get same income client channel
     */
    public static Channel getSameClientChannel(Channel channel) {
        if (channel.isActive()) {
            return channel;
        }
        RpcContext rpcContext = getContextFromIdentified(channel);
        if (rpcContext == null) {
            LOGGER.error("rpcContext is null,channel:{},active:{}", channel, channel.isActive());
            return null;
        }
        if (rpcContext.getChannel().isActive()) {
            // recheck
            return rpcContext.getChannel();
        }
        Integer clientPort = ChannelUtil.getClientPortFromChannel(channel);
        NettyPoolKey.TransactionRole clientRole = rpcContext.getClientRole();
        if (clientRole == NettyPoolKey.TransactionRole.TMROLE) {
            String clientIdentified = rpcContext.getApplicationId()
                    + Constants.CLIENT_ID_SPLIT_CHAR
                    + ChannelUtil.getClientIpFromChannel(channel);
            if (!TM_CHANNELS.containsKey(clientIdentified)) {
                return null;
            }
            ConcurrentMap<Integer, RpcContext> clientRpcMap = TM_CHANNELS.get(clientIdentified);
            return getChannelFromSameClientMap(clientRpcMap, clientPort);
        } else if (clientRole == NettyPoolKey.TransactionRole.RMROLE) {
            ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> clientRMHolderMap =
                    rpcContext.getClientRMHolderMap();
            if (CollectionUtils.isNotEmpty(clientRMHolderMap)) {
                for (Map<Integer, RpcContext> clientRmMap : clientRMHolderMap.values()) {
                    Channel sameClientChannel = getChannelFromSameClientMap(clientRmMap, clientPort);
                    if (sameClientChannel != null) {
                        return sameClientChannel;
                    }
                }
            }
        }
        return null;
    }

    private static Channel getChannelFromSameClientMap(Map<Integer, RpcContext> clientChannelMap, int exclusivePort) {
        if (clientChannelMap != null && !clientChannelMap.isEmpty()) {
            for (ConcurrentMap.Entry<Integer, RpcContext> entry : clientChannelMap.entrySet()) {
                if (entry.getKey() == exclusivePort) {
                    clientChannelMap.remove(entry.getKey());
                    continue;
                }
                Channel channel = entry.getValue().getChannel();
                if (channel.isActive()) {
                    return channel;
                }
                clientChannelMap.remove(entry.getKey());
            }
        }
        return null;
    }

    /**
     * Gets get channel.
     *
     * @param resourceId Resource ID
     * @param clientId   Client ID - ApplicationId:IP:Port
     * @param tryOtherApp try other app
     * @return Corresponding channel, NULL if not found.
     */
    public static Channel getChannel(String resourceId, String clientId, boolean tryOtherApp) {
        Channel resultChannel = null;

        String[] clientIdInfo = readClientId(clientId);

        if (clientIdInfo == null || clientIdInfo.length != 3) {
            throw new FrameworkException("Invalid Client ID: " + clientId);
        }

        if (StringUtils.isBlank(resourceId)) {
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("No channel is available, resourceId is null or empty");
            }
            return null;
        }

        String targetApplicationId = clientIdInfo[0];
        String targetIP = clientIdInfo[1];
        int targetPort = Integer.parseInt(clientIdInfo[2]);

        ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>> applicationIdMap =
                RM_CHANNELS.get(resourceId);

        if (targetApplicationId == null || applicationIdMap == null || applicationIdMap.isEmpty()) {
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("No channel is available for resource[{}]", resourceId);
            }
            return null;
        }

        ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> ipMap = applicationIdMap.get(targetApplicationId);

        if (ipMap != null && !ipMap.isEmpty()) {
            // Firstly, try to find the original channel through which the branch was registered.
            ConcurrentMap<Integer, RpcContext> portMapOnTargetIP = ipMap.get(targetIP);
            if (portMapOnTargetIP != null && !portMapOnTargetIP.isEmpty()) {
                RpcContext exactRpcContext = portMapOnTargetIP.get(targetPort);
                if (exactRpcContext != null) {
                    Channel channel = exactRpcContext.getChannel();
                    if (channel.isActive()) {
                        resultChannel = channel;
                        if (LOGGER.isDebugEnabled()) {
                            LOGGER.debug("Just got exactly the one {} for {}", channel, clientId);
                        }
                    } else {
                        if (portMapOnTargetIP.remove(targetPort, exactRpcContext)) {
                            if (LOGGER.isInfoEnabled()) {
                                LOGGER.info("Removed inactive {}", channel);
                            }
                        }
                    }
                }

                // The original channel was broken, try another one.
                if (resultChannel == null) {
                    for (ConcurrentMap.Entry<Integer, RpcContext> portMapOnTargetIPEntry :
                            portMapOnTargetIP.entrySet()) {
                        Channel channel = portMapOnTargetIPEntry.getValue().getChannel();

                        if (channel.isActive()) {
                            resultChannel = channel;
                            if (LOGGER.isInfoEnabled()) {
                                LOGGER.info(
                                        "Choose {} on the same IP[{}] as alternative of {}",
                                        channel,
                                        targetIP,
                                        clientId);
                            }
                            break;
                        } else {
                            if (portMapOnTargetIP.remove(
                                    portMapOnTargetIPEntry.getKey(), portMapOnTargetIPEntry.getValue())) {
                                if (LOGGER.isInfoEnabled()) {
                                    LOGGER.info("Removed inactive {}", channel);
                                }
                            }
                        }
                    }
                }
            }

            // No channel on the app node, try another one.
            if (resultChannel == null) {
                for (ConcurrentMap.Entry<String, ConcurrentMap<Integer, RpcContext>> ipMapEntry : ipMap.entrySet()) {
                    if (ipMapEntry.getKey().equals(targetIP)) {
                        continue;
                    }

                    ConcurrentMap<Integer, RpcContext> portMapOnOtherIP = ipMapEntry.getValue();
                    if (portMapOnOtherIP == null || portMapOnOtherIP.isEmpty()) {
                        continue;
                    }

                    for (ConcurrentMap.Entry<Integer, RpcContext> portMapOnOtherIPEntry : portMapOnOtherIP.entrySet()) {
                        Channel channel = portMapOnOtherIPEntry.getValue().getChannel();

                        if (channel.isActive()) {
                            resultChannel = channel;
                            if (LOGGER.isInfoEnabled()) {
                                LOGGER.info(
                                        "Choose {} on the same application[{}] as alternative of {}",
                                        channel,
                                        targetApplicationId,
                                        clientId);
                            }
                            break;
                        } else {
                            if (portMapOnOtherIP.remove(
                                    portMapOnOtherIPEntry.getKey(), portMapOnOtherIPEntry.getValue())) {
                                if (LOGGER.isInfoEnabled()) {
                                    LOGGER.info("Removed inactive {}", channel);
                                }
                            }
                        }
                    }
                    if (resultChannel != null) {
                        break;
                    }
                }
            }
        }

        if (resultChannel == null && tryOtherApp) {
            resultChannel = tryOtherApp(applicationIdMap, targetApplicationId);

            if (resultChannel == null) {
                if (LOGGER.isInfoEnabled()) {
                    LOGGER.info("No channel is available for resource[{}] as alternative of {}", resourceId, clientId);
                }
            } else {
                if (LOGGER.isInfoEnabled()) {
                    LOGGER.info(
                            "Choose {} on the same resource[{}] as alternative of {}",
                            resultChannel,
                            resourceId,
                            clientId);
                }
            }
        }

        return resultChannel;
    }

    private static Channel tryOtherApp(
            ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>> applicationIdMap,
            String myApplicationId) {
        Channel chosenChannel = null;
        for (ConcurrentMap.Entry<String, ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>>>
                applicationIdMapEntry : applicationIdMap.entrySet()) {
            if (!StringUtils.isNullOrEmpty(myApplicationId)
                    && applicationIdMapEntry.getKey().equals(myApplicationId)) {
                continue;
            }

            ConcurrentMap<String, ConcurrentMap<Integer, RpcContext>> targetIPMap = applicationIdMapEntry.getValue();
            if (targetIPMap == null || targetIPMap.isEmpty()) {
                continue;
            }

            for (ConcurrentMap.Entry<String, ConcurrentMap<Integer, RpcContext>> targetIPMapEntry :
                    targetIPMap.entrySet()) {
                ConcurrentMap<Integer, RpcContext> portMap = targetIPMapEntry.getValue();
                if (portMap == null || portMap.isEmpty()) {
                    continue;
                }

                for (ConcurrentMap.Entry<Integer, RpcContext> portMapEntry : portMap.entrySet()) {
                    Channel channel = portMapEntry.getValue().getChannel();
                    if (channel.isActive()) {
                        chosenChannel = channel;
                        break;
                    } else {
                        if (portMap.remove(portMapEntry.getKey(), portMapEntry.getValue())) {
                            if (LOGGER.isInfoEnabled()) {
                                LOGGER.info("Removed inactive {}", channel);
                            }
                        }
                    }
                }
                if (chosenChannel != null) {
                    break;
                }
            }
            if (chosenChannel != null) {
                break;
            }
        }
        return chosenChannel;
    }

    /**
     * get rm channels
     *
     * @return the rm channels,key:resourceId,value:channel
     */
    public static Map<String, Channel> getRmChannels() {
        if (RM_CHANNELS.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Channel> channels = new HashMap<>(RM_CHANNELS.size());
        RM_CHANNELS.forEach((resourceId, value) -> {
            Channel channel = tryOtherApp(value, null);
            if (channel == null) {
                return;
            }
            channels.put(resourceId, channel);
        });
        return channels;
    }
}
