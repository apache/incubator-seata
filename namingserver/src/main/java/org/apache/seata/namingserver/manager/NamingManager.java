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
package org.apache.seata.namingserver.manager;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.RemovalListener;
import jakarta.annotation.PostConstruct;
import org.apache.seata.common.NamingServerConstants;
import org.apache.seata.common.metadata.Cluster;
import org.apache.seata.common.metadata.ClusterRole;
import org.apache.seata.common.metadata.Node;
import org.apache.seata.common.metadata.namingserver.NamingServerNode;
import org.apache.seata.common.metadata.namingserver.Unit;
import org.apache.seata.common.result.Result;
import org.apache.seata.common.result.SingleResult;
import org.apache.seata.common.util.ManagementTls;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.namingserver.entity.bo.ClusterBO;
import org.apache.seata.namingserver.entity.bo.NamespaceBO;
import org.apache.seata.namingserver.entity.bo.NamespaceData;
import org.apache.seata.namingserver.entity.pojo.ClusterData;
import org.apache.seata.namingserver.entity.vo.NamespaceVO;
import org.apache.seata.namingserver.entity.vo.monitor.ClusterVO;
import org.apache.seata.namingserver.listener.ClusterChangeEvent;
import org.apache.seata.namingserver.metrics.NamingServerMetricsManager;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.apache.seata.common.NamingServerConstants.CONSTANT_GROUP;

@Component
public class NamingManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(NamingManager.class);
    private final ConcurrentMap<InetSocketAddress, Long> instanceLiveTable;
    private volatile LoadingCache<String /* VGroup */, ConcurrentMap<String /* namespace */, NamespaceBO>> vGroupMap;
    private final ConcurrentMap<String /* namespace */, ConcurrentMap<String /* clusterName */, ClusterData>>
            namespaceClusterDataMap;

    @Value("${heartbeat.threshold:90000}")
    private int heartbeatTimeThreshold;

    @Value("${heartbeat.period:60000}")
    private int heartbeatCheckTimePeriod;

    protected final ScheduledExecutorService heartBeatCheckService =
            new ScheduledThreadPoolExecutor(1, new CustomizableThreadFactory("heartBeatCheckExcuter"));

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private NamingServerMetricsManager metricsManager;

    @Autowired
    private RestClient restClient;

    public NamingManager() {
        this.instanceLiveTable = new ConcurrentHashMap<>();
        this.namespaceClusterDataMap = new ConcurrentHashMap<>();
    }

    @PostConstruct
    public void init() {
        this.vGroupMap = Caffeine.newBuilder()
                .expireAfterAccess(heartbeatTimeThreshold + 1000, TimeUnit.MILLISECONDS) // expired time
                .maximumSize(Integer.MAX_VALUE)
                .removalListener(new RemovalListener<Object, Object>() {

                    @Override
                    public void onRemoval(@Nullable Object key, @Nullable Object value, @NonNull RemovalCause cause) {
                        if (LOGGER.isDebugEnabled()) {
                            LOGGER.debug("vgroup map expired,vgroup:{},namespace:{}", key, value);
                        }
                    }
                })
                .build(k -> new ConcurrentHashMap<>());
        this.heartBeatCheckService.scheduleAtFixedRate(
                () -> {
                    try {
                        instanceHeartBeatCheck();
                    } catch (Exception e) {
                        LOGGER.error("Heart Beat Check Exception:{}", e.getMessage(), e);
                    }
                },
                heartbeatCheckTimePeriod,
                heartbeatCheckTimePeriod,
                TimeUnit.MILLISECONDS);

        // Register metrics data supplier
        metricsManager.setNamespaceClusterDataSupplier(() -> namespaceClusterDataMap);
    }

    public List<ClusterVO> monitorCluster(String namespace) {
        Map<String, ClusterVO> clusterVOHashMap = new HashMap<>();
        Map<String, ClusterData> clusterDataMap = namespaceClusterDataMap.get(namespace);

        if (clusterDataMap != null) {
            for (Map.Entry<String, ClusterData> entry : clusterDataMap.entrySet()) {
                String clusterName = entry.getKey();
                ClusterData clusterData = entry.getValue();
                clusterVOHashMap.put(clusterName, ClusterVO.convertFromClusterData(clusterData));
            }
        } else {
            LOGGER.warn("no cluster in namespace:{}", namespace);
        }

        vGroupMap.asMap().forEach((vGroup, namespaceMap) -> {
            NamespaceBO namespaceBO = namespaceMap.get(namespace);
            if (namespaceBO != null) {
                namespaceBO.getClusterMap().forEach((clusterName, clusterBO) -> {
                    ClusterVO clusterVO = clusterVOHashMap.get(clusterName);
                    if (clusterVO != null) {
                        clusterVO.addMapping(vGroup);
                    }
                });
            }
        });
        return new ArrayList<>(clusterVOHashMap.values());
    }

    public ClusterData getClusterData(String namespace, String clusterName) {
        Map<String, ClusterData> clusterDataMap = namespaceClusterDataMap.get(namespace);
        if (clusterDataMap != null) {
            return clusterDataMap.get(clusterName);
        }
        return null;
    }

    public Result<String> createGroup(String namespace, String vGroup, String clusterName, String unitName) {
        return createGroup(namespace, vGroup, clusterName, unitName, true);
    }

    public Result<String> createGroup(
            String namespace, String vGroup, String clusterName, String unitName, boolean checkExist) {
        // If unitName is blank, find it from cluster
        String actualUnitName = unitName;
        if (StringUtils.isBlank(unitName)) {
            Map<String, ClusterData> clusterDataMap = namespaceClusterDataMap.get(namespace);
            if (clusterDataMap != null) {
                ClusterData clusterData = clusterDataMap.get(clusterName);
                if (clusterData != null && !CollectionUtils.isEmpty(clusterData.getUnitData())) {
                    Optional<Map.Entry<String, Unit>> optionalEntry =
                            clusterData.getUnitData().entrySet().stream().findFirst();
                    if (optionalEntry.isPresent()) {
                        actualUnitName = optionalEntry.get().getKey();
                    }
                }
            }
        }
        if (StringUtils.isBlank(actualUnitName)) {
            LOGGER.error("no available unit for namespace {} and cluster {}", namespace, clusterName);
            return new Result<>("400", "no available unit for cluster: " + clusterName);
        }
        // Check if vGroup already exists
        if (checkExist && vGroupMap.getIfPresent(vGroup) != null) {
            LOGGER.error("vGroup {} already exists", vGroup);
            return new Result<>("400", "vGroup " + vGroup + " already exists");
        }
        // add vGroup in new cluster
        List<NamingServerNode> nodeList = getInstances(namespace, clusterName);
        if (nodeList == null || nodeList.size() == 0) {
            LOGGER.error("no instance in cluster {}", clusterName);
            return new Result<>("301", "no instance in cluster:" + clusterName);
        } else {
            List<NamingServerNode> filteredNodes = nodeList.stream()
                    .filter(n -> n.getRole() == ClusterRole.LEADER || n.getRole() == ClusterRole.MEMBER)
                    .sorted((o1, o2) -> Long.compare(o2.getTerm(), o1.getTerm()))
                    .collect(Collectors.toList());
            if (filteredNodes.isEmpty()) {
                LOGGER.error("no suitable instance (LEADER or MEMBER) in cluster {}", clusterName);
                return new Result<>("301", "no suitable instance in cluster:" + clusterName);
            }
            NamingServerNode node = filteredNodes.get(0);
            String controlHost = node.getControl().getHost();
            int controlPort = node.getControl().getPort();
            String httpUrl = ManagementTls.scheme() + "://"
                    + controlHost
                    + NamingServerConstants.IP_PORT_SPLIT_CHAR
                    + controlPort
                    + NamingServerConstants.HTTP_ADD_GROUP_SUFFIX;
            HashMap<String, String> params = new HashMap<>();
            params.put(CONSTANT_GROUP, vGroup);
            params.put(NamingServerConstants.CONSTANT_UNIT, actualUnitName);
            try {
                int statusCode = executeControlRequest(httpUrl, params);
                if (statusCode != 200) {
                    return new Result<>(String.valueOf(statusCode), "add vGroup in new cluster failed");
                }
                LOGGER.info(
                        "namespace: {} add vGroup: {} in new cluster: {} successfully!",
                        namespace,
                        vGroup,
                        clusterName);
            } catch (RestClientException e) {
                LOGGER.error("add vGroup in new cluster failed:{}", e.getMessage(), e);
                return new Result<>("500", "add vGroup in new cluster failed");
            }
        }
        return new Result<>("200", "add vGroup successfully!");
    }

    public Result<String> removeGroup(Unit unit, String vGroup, String clusterName, String namespace, String unitName) {
        if (unit != null && !CollectionUtils.isEmpty(unit.getNamingInstanceList())) {
            Node node = unit.getNamingInstanceList().get(0);
            String httpUrl = ManagementTls.scheme() + "://"
                    + node.getControl().getHost()
                    + NamingServerConstants.IP_PORT_SPLIT_CHAR
                    + node.getControl().getPort()
                    + NamingServerConstants.HTTP_REMOVE_GROUP_SUFFIX;
            HashMap<String, String> params = new HashMap<>();
            params.put(CONSTANT_GROUP, vGroup);
            params.put(NamingServerConstants.CONSTANT_UNIT, unitName);
            try {
                int statusCode = executeControlRequest(httpUrl, params);
                if (statusCode != 200) {
                    LOGGER.warn("remove vGroup in old cluster failed");
                    return new Result<>(
                            String.valueOf(statusCode),
                            "removing vGroup " + vGroup + " in old cluster " + clusterName + " failed");
                }
                LOGGER.info(
                        "namespace: {} remove vGroup: {} in new cluster: {} successfully!",
                        namespace,
                        vGroup,
                        clusterName);
            } catch (RestClientException e) {
                LOGGER.error("handle removing vGroup in old cluster failed:{}", e.getMessage(), e);
                return new Result<>(
                        "500", "handle removing vGroup " + vGroup + " in old cluster " + clusterName + " failed");
            }
        }
        return new Result<>("200", "remove group in old cluster successfully!");
    }

    private int executeControlRequest(String httpUrl, Map<String, String> params) {
        URI targetUri = buildControlUri(httpUrl, params);
        Integer statusCode = restClient
                .get()
                .uri(targetUri)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .exchange((request, response) -> response.getStatusCode().value());
        return Objects.requireNonNull(statusCode);
    }

    private URI buildControlUri(String httpUrl, Map<String, String> params) {
        String rawUrl = Objects.requireNonNull(httpUrl);
        String baseUrl = rawUrl.endsWith("?") ? rawUrl.substring(0, rawUrl.length() - 1) : rawUrl;
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl);
        params.forEach(builder::queryParam);
        return Objects.requireNonNull(builder.build().encode().toUri());
    }

    public boolean addGroup(String namespace, String clusterName, String unitName, String vGroup) {
        try {
            ClusterBO clusterBO = vGroupMap
                    .get(vGroup, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(namespace, k -> new NamespaceBO())
                    .getCluster(clusterName);
            if (clusterBO != null) {
                boolean needNotify = !clusterBO.getUnitNames().contains(unitName);
                NamespaceBO namespaceBO = vGroupMap.getIfPresent(vGroup).get(namespace);
                namespaceBO.removeOldCluster(clusterName);
                if (needNotify) {
                    clusterBO.addUnit(unitName);
                }
                return needNotify;
            }
        } catch (Exception e) {
            LOGGER.error("change vGroup mapping failed,vGroup:{},error:{}", vGroup, e.getMessage(), e);
        }
        return false;
    }

    public void notifyClusterChange(String vGroup, String namespace, String clusterName, String unitName, long term) {

        Optional.ofNullable(vGroupMap.asMap().get(vGroup))
                .flatMap(map -> Optional.ofNullable(map.get(namespace))
                        .flatMap(namespaceBO -> Optional.ofNullable(namespaceBO.getCluster(clusterName))))
                .ifPresent(clusterBO -> {
                    applicationContext.publishEvent(new ClusterChangeEvent(this, vGroup, namespace, clusterName, term));
                });
    }

    public boolean registerInstances(List<NamingServerNode> node, String namespace, String clusterName) {
        boolean result = true;
        for (NamingServerNode namingServerNode : node) {
            result = registerInstance(namingServerNode, namespace, clusterName, namingServerNode.getUnit());
        }
        return result;
    }

    public boolean registerInstance(NamingServerNode node, String namespace, String clusterName, String unitName) {
        if (node == null) {
            return false;
        }
        try {
            Map<String, ClusterData> clusterDataHashMap =
                    namespaceClusterDataMap.computeIfAbsent(namespace, k -> new ConcurrentHashMap<>());

            // add instance in cluster
            // create cluster when there is no cluster in clusterDataHashMap
            ClusterData clusterData = clusterDataHashMap.computeIfAbsent(
                    clusterName,
                    key -> new ClusterData(
                            clusterName, (String) node.getMetadata().get("cluster-type")));
            boolean hasChanged = clusterData.registerInstance(node, unitName);
            Object mappingObj = node.getMetadata().get(CONSTANT_GROUP);
            // if extended metadata includes vgroup mapping relationship, add it in
            // clusterData
            if (mappingObj instanceof Map) {
                Map<String, String> vGroups = (Map<String, String>) mappingObj;
                vGroups.forEach((k, v) -> {
                    // In non-raft mode, a unit is one-to-one with a node, and the unitName is
                    // stored on the node.
                    // In raft mode, the unitName is equal to the raft-group, so the node's unitName
                    // cannot be used.
                    boolean changed = addGroup(namespace, clusterName, StringUtils.isBlank(v) ? unitName : v, k);
                    if (hasChanged || changed) {
                        notifyClusterChange(k, namespace, clusterName, unitName, node.getTerm());
                    }
                });
            }
            instanceLiveTable.put(
                    new InetSocketAddress(
                            node.getTransaction().getHost(),
                            node.getTransaction().getPort()),
                    System.currentTimeMillis());

            // Immediately refresh cluster node count metrics
            metricsManager.refreshClusterNodeCountMetrics();
        } catch (Exception e) {
            LOGGER.error("Instance registered failed:{}", e.getMessage(), e);
            return false;
        }
        return true;
    }

    public boolean unregisterInstance(String namespace, String clusterName, String unitName, NamingServerNode node) {
        try {
            Map<String, ClusterData> clusterMap = namespaceClusterDataMap.get(namespace);
            if (clusterMap != null) {
                ClusterData clusterData = clusterMap.get(clusterName);
                if (clusterData.getUnitData() != null
                        && clusterData.getUnitData().containsKey(unitName)) {
                    clusterData.removeInstance(node, unitName);
                    Object vgroupMap = node.getMetadata().get(CONSTANT_GROUP);
                    if (vgroupMap instanceof Map) {
                        ((Map<String, Object>) vgroupMap).forEach((group, realUnitName) -> {
                            vGroupMap
                                    .get(group, k -> new ConcurrentHashMap<>())
                                    .get(namespace)
                                    .getCluster(clusterName)
                                    .remove(realUnitName == null ? unitName : (String) realUnitName);
                            notifyClusterChange(group, namespace, clusterName, unitName, node.getTerm());
                        });
                    }

                    instanceLiveTable.remove(new InetSocketAddress(
                            node.getTransaction().getHost(),
                            node.getTransaction().getPort()));
                }
            }

            // Immediately refresh cluster node count metrics
            metricsManager.refreshClusterNodeCountMetrics();
        } catch (Exception e) {
            LOGGER.error("Instance unregistered failed:{}", e.getMessage(), e);
            return false;
        }
        return true;
    }

    public List<Cluster> getClusterListByVgroup(String vGroup, String namespace) {
        // find the cluster where the transaction group is located
        Map<String /* VGroup */, ConcurrentMap<String /* namespace */, NamespaceBO>> concurrentVgroupMap =
                new HashMap<>(vGroupMap.asMap());
        Map<String /* namespace */, NamespaceBO> vgroupNamespaceMap = concurrentVgroupMap.get(vGroup);
        List<Cluster> clusterList = new ArrayList<>();
        if (!CollectionUtils.isEmpty(vgroupNamespaceMap)) {
            NamespaceBO namespaceBO = vgroupNamespaceMap.get(namespace);
            ConcurrentMap<String /* clusterName */, ClusterData> clusterDataMap =
                    namespaceClusterDataMap.get(namespace);
            if (namespaceBO != null && !CollectionUtils.isEmpty(clusterDataMap)) {
                clusterList.addAll(namespaceBO.getCluster(clusterDataMap));
            }
        }
        return clusterList;
    }

    public List<NamingServerNode> getInstances(String namespace, String clusterName) {
        return getInstances(namespace, clusterName, false);
    }

    public List<NamingServerNode> getInstances(String namespace, String clusterName, boolean readOnly) {
        Map<String, ClusterData> clusterDataHashMap = namespaceClusterDataMap.get(namespace);
        if (clusterDataHashMap == null) {
            LOGGER.warn("no clusters in namespace: {}", namespace);
            return Collections.emptyList();
        }
        ClusterData clusterData = clusterDataHashMap.get(clusterName);
        if (clusterData == null) {
            LOGGER.warn("no instances in {} : {}", namespace, clusterName);
            return Collections.emptyList();
        }
        return readOnly
                ? clusterData.getInstanceList()
                : clusterData.getInstanceList().stream()
                        .filter(node -> node.getRole() == ClusterRole.LEADER || node.getRole() == ClusterRole.MEMBER)
                        .collect(Collectors.toList());
    }

    public List<NamingServerNode> getInstancesByVgroupAndNamespace(String namespace, String vgroup, boolean readOnly) {
        List<Cluster> clusters = getClusterListByVgroup(vgroup, namespace);
        if (CollectionUtils.isEmpty(clusters)) {
            return Collections.emptyList();
        } else {
            return getInstances(namespace, clusters.get(0).getClusterName(), readOnly);
        }
    }

    public void instanceHeartBeatCheck() {
        for (String namespace : namespaceClusterDataMap.keySet()) {
            for (ClusterData clusterData :
                    namespaceClusterDataMap.get(namespace).values()) {
                for (Unit unit : clusterData.getUnitData().values()) {
                    List<NamingServerNode> removeList = new ArrayList<>();
                    for (NamingServerNode instance : unit.getNamingInstanceList()) {
                        InetSocketAddress inetSocketAddress = new InetSocketAddress(
                                instance.getTransaction().getHost(),
                                instance.getTransaction().getPort());
                        long lastHeatBeatTimeStamp = instanceLiveTable.getOrDefault(inetSocketAddress, (long) 0);
                        if (Math.abs(lastHeatBeatTimeStamp - System.currentTimeMillis()) > heartbeatTimeThreshold) {
                            instanceLiveTable.remove(inetSocketAddress);
                            removeList.add(instance);
                        }
                    }
                    if (!CollectionUtils.isEmpty(removeList)) {
                        unit.getNamingInstanceList().removeAll(removeList);
                        for (NamingServerNode instance : removeList) {
                            clusterData.removeInstance(instance, unit.getUnitName());
                            Object vgoupMap = instance.getMetadata().get(CONSTANT_GROUP);
                            if (vgoupMap instanceof Map) {
                                ((Map<String, Object>) vgoupMap).forEach((group, unitName) -> {
                                    ClusterBO clusterBO = vGroupMap
                                            .get(group)
                                            .computeIfAbsent(namespace, k -> new NamespaceBO())
                                            .getCluster(clusterData.getClusterName());
                                    Set<String> units = clusterBO.getUnitNames();
                                    if (units != null) {
                                        units.remove(unitName == null ? instance.getUnit() : unitName);
                                        notifyClusterChange(
                                                group, namespace, clusterData.getClusterName(), unit.getUnitName(), -1);
                                    }
                                });
                            }

                            LOGGER.warn(
                                    "{} instance has gone offline",
                                    instance.getTransaction().getHost() + ":"
                                            + instance.getTransaction().getPort());
                        }

                        // Immediately refresh cluster node count metrics after removing offline
                        // instances
                        metricsManager.refreshClusterNodeCountMetrics();
                    }
                }
            }
        }
    }

    public Result<String> changeGroup(String namespace, String vGroup, String clusterName, String unitName) {
        long changeTime = System.currentTimeMillis();
        ConcurrentMap<String, NamespaceBO> namespaceMap = new ConcurrentHashMap<>(vGroupMap.get(vGroup));
        Result<String> res = createGroup(namespace, vGroup, clusterName, unitName, false);
        if (!res.isSuccess()) {
            LOGGER.error("add vgroup failed! {}", res.getMessage());
            return res;
        }
        Set<String> currentNamespaces = namespaceMap.keySet();
        Map<String, Set<String>> namespaceClusters = new HashMap<>();
        for (String currentNamespace : currentNamespaces) {
            namespaceClusters.put(
                    currentNamespace,
                    new HashSet<>(
                            namespaceMap.get(currentNamespace).getClusterMap().keySet()));
        }
        AtomicReference<Result<String>> result = new AtomicReference<>();
        namespaceClusters.forEach((oldNamespace, clusters) -> {
            for (String cluster : clusters) {
                Optional.ofNullable(namespaceClusterDataMap.get(oldNamespace))
                        .flatMap(map -> Optional.ofNullable(map.get(cluster)))
                        .ifPresent(clusterData -> {
                            if (!CollectionUtils.isEmpty(clusterData.getUnitData())) {
                                Optional<Map.Entry<String, Unit>> optionalEntry =
                                        clusterData.getUnitData().entrySet().stream()
                                                .findFirst();
                                if (optionalEntry.isPresent()) {
                                    String unit = optionalEntry.get().getKey();
                                    Unit unitData = optionalEntry.get().getValue();
                                    result.set(removeGroup(
                                            unitData, vGroup, cluster, oldNamespace, unitData.getUnitName()));
                                    notifyClusterChange(vGroup, namespace, cluster, unit, changeTime);
                                }
                            }
                        });
            }
        });
        return Optional.ofNullable(result.get()).orElseGet(() -> new Result<>("200", "change vGroup successfully!"));
    }

    public SingleResult<Map<String, NamespaceVO>> namespace() {
        // Collect data using helper method
        NamespaceData data = collectNamespaceData();

        Map<String, NamespaceVO> namespaceVOs = new HashMap<>();
        if (data.getVgroupsMap().isEmpty()) {
            data.getClustersMap().forEach((namespace, clusters) -> {
                NamespaceVO namespaceVO = new NamespaceVO();
                namespaceVO.setClusters(new ArrayList<>(clusters));
                namespaceVOs.put(namespace, namespaceVO);
            });
        } else {
            data.getVgroupsMap().forEach((namespace, vgroups) -> {
                NamespaceVO namespaceVO = namespaceVOs.computeIfAbsent(namespace, k -> new NamespaceVO());
                Set<String> clusters = data.getClustersMap().get(namespace);
                namespaceVO.setClusters(new ArrayList<>(clusters != null ? clusters : Collections.emptyList()));
                namespaceVO.setVgroups(new ArrayList<>(vgroups));
            });
        }

        return SingleResult.success(namespaceVOs);
    }

    public SingleResult<Map<String, org.apache.seata.namingserver.entity.vo.v2.NamespaceVO>> namespaceV2() {
        // Collect data using helper method
        NamespaceData data = collectNamespaceData();

        // Build NamespaceVOv2
        Map<String, org.apache.seata.namingserver.entity.vo.v2.NamespaceVO> namespaceVOs = new HashMap<>();
        data.getClustersMap().forEach((namespace, clusters) -> {
            org.apache.seata.namingserver.entity.vo.v2.NamespaceVO namespaceVO =
                    new org.apache.seata.namingserver.entity.vo.v2.NamespaceVO();
            Map<String, org.apache.seata.namingserver.entity.vo.v2.ClusterVO> clusterVOMap = new HashMap<>();

            clusters.forEach(cluster -> {
                org.apache.seata.namingserver.entity.vo.v2.ClusterVO clusterVO =
                        new org.apache.seata.namingserver.entity.vo.v2.ClusterVO();

                // Set units and type for this cluster
                Map<String, ClusterData> clusterDataMap = namespaceClusterDataMap.get(namespace);
                String clusterType = "default";
                List<String> unitNames = new ArrayList<>();
                if (clusterDataMap != null) {
                    ClusterData clusterData = clusterDataMap.get(cluster);
                    if (clusterData != null) {
                        unitNames = clusterData.getUnitData().values().stream()
                                .map(Unit::getUnitName)
                                .collect(Collectors.toList());
                        clusterType = clusterData.getClusterType();
                        clusterVO.setType(clusterType);
                    }
                }
                clusterVO.setUnits(unitNames);

                // Set vgroups (same logic for all cluster types)
                Map<String, Set<String>> clusterVgSet =
                        data.getClusterVgroupsMap().get(namespace);
                Set<String> vgSet = clusterVgSet != null ? clusterVgSet.get(cluster) : null;
                clusterVO.setVgroups(vgSet != null ? new ArrayList<>(vgSet) : new ArrayList<>());

                clusterVOMap.put(cluster, clusterVO);
            });

            namespaceVO.setClusters(clusterVOMap);
            namespaceVOs.put(namespace, namespaceVO);
        });

        return SingleResult.success(namespaceVOs);
    }

    // Helper method to collect namespace data
    private NamespaceData collectNamespaceData() {
        Map<String, Set<String>> clustersMap = new HashMap<>();
        Map<String, Set<String>> vgroupsMap = new HashMap<>();
        Map<String, Map<String, Set<String>>> clusterVgroupsMap = new HashMap<>(); // namespace -> cluster -> vgroups

        // Collect all namespaces
        Set<String> allNamespaces = new HashSet<>(namespaceClusterDataMap.keySet());
        vGroupMap.asMap().values().forEach(namespaceMap -> allNamespaces.addAll(namespaceMap.keySet()));

        // Initialize maps for all namespaces
        allNamespaces.forEach(namespace -> {
            clustersMap.computeIfAbsent(namespace, k -> new HashSet<>());
            vgroupsMap.computeIfAbsent(namespace, k -> new HashSet<>());
            clusterVgroupsMap.computeIfAbsent(namespace, k -> new HashMap<>());
        });

        // Collect all clusters from namespaceClusterDataMap
        namespaceClusterDataMap.forEach((namespace, clusterDataMap) -> {
            Set<String> clusters = clustersMap.get(namespace);
            clusters.addAll(clusterDataMap.keySet());
        });

        // Collect vgroups and build cluster to vgroups mapping
        Map<String /* VGroup */, ConcurrentMap<String /* namespace */, NamespaceBO>> currentVGroupMap =
                new HashMap<>(vGroupMap.asMap());
        currentVGroupMap.forEach((vGroup, namespaceMap) -> namespaceMap.forEach((namespace, namespaceBO) -> {
            Set<String> vgroups = vgroupsMap.get(namespace);
            vgroups.add(vGroup);

            // Build cluster to vgroups mapping
            Map<String, Set<String>> clusterVg = clusterVgroupsMap.get(namespace);

            namespaceBO.getClusterMap().forEach((clusterName, clusterBO) -> {
                Set<String> vgSet = clusterVg.computeIfAbsent(clusterName, k -> new HashSet<>());
                vgSet.add(vGroup);
            });
        }));

        return new NamespaceData(clustersMap, vgroupsMap, clusterVgroupsMap);
    }
}
