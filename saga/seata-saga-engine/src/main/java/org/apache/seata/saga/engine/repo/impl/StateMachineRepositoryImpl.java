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
package org.apache.seata.saga.engine.repo.impl;

import org.apache.seata.common.lock.ResourceLock;
import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.saga.engine.repo.StateMachineRepository;
import org.apache.seata.saga.engine.sequence.SeqGenerator;
import org.apache.seata.saga.engine.sequence.UUIDSeqGenerator;
import org.apache.seata.saga.engine.store.StateLangStore;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.StateMachine;
import org.apache.seata.saga.statelang.parser.StateMachineParserFactory;
import org.apache.seata.saga.statelang.parser.utils.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * StateMachineRepository Implementation
 *
 */
public class StateMachineRepositoryImpl implements StateMachineRepository {

    private static final Logger LOGGER = LoggerFactory.getLogger(StateMachineRepositoryImpl.class);
    private final ResourceLock itemLock = new ResourceLock();
    private Map<
                    String
                    /** Name_Tenant **/
                    ,
                    Item>
            stateMachineMapByNameAndTenant = new ConcurrentHashMap<>();
    private Map<
                    String
                    /** Id **/
                    ,
                    Item>
            stateMachineMapById = new ConcurrentHashMap<>();
    private StateLangStore stateLangStore;
    private SeqGenerator seqGenerator = new UUIDSeqGenerator();
    private String charset = "UTF-8";
    private String defaultTenantId;
    private String jsonParserName = DomainConstants.DEFAULT_JSON_PARSER;

    @Override
    public StateMachine getStateMachineById(String stateMachineId) {
        Item item = CollectionUtils.computeIfAbsent(stateMachineMapById, stateMachineId, key -> new Item());
        if (item.getValue() == null && stateLangStore != null) {
            try (ResourceLock ignored = itemLock.obtain()) {
                if (item.getValue() == null) {
                    StateMachine stateMachine = stateLangStore.getStateMachineById(stateMachineId);
                    if (stateMachine != null) {
                        StateMachine parsedStatMachine = StateMachineParserFactory.getStateMachineParser(jsonParserName)
                                .parse(stateMachine.getContent());
                        if (parsedStatMachine == null) {
                            throw new RuntimeException("Parse State Language failed, stateMachineId:"
                                    + stateMachine.getId() + ", name:" + stateMachine.getName());
                        }
                        stateMachine.setStartState(parsedStatMachine.getStartState());
                        stateMachine.getStates().putAll(parsedStatMachine.getStates());
                        item.setValue(stateMachine);
                        stateMachineMapById.put(stateMachine.getName() + "_" + stateMachine.getTenantId(), item);
                    }
                }
            }
        }
        return item.getValue();
    }

    @Override
    public StateMachine getStateMachine(String stateMachineName, String tenantId) {
        Item item = CollectionUtils.computeIfAbsent(
                stateMachineMapByNameAndTenant, stateMachineName + "_" + tenantId, key -> new Item());
        if (item.getValue() == null && stateLangStore != null) {
            try (ResourceLock ignored = itemLock.obtain()) {
                if (item.getValue() == null) {
                    StateMachine stateMachine = stateLangStore.getLastVersionStateMachine(stateMachineName, tenantId);
                    if (stateMachine != null) {
                        StateMachine parsedStatMachine = StateMachineParserFactory.getStateMachineParser(jsonParserName)
                                .parse(stateMachine.getContent());
                        if (parsedStatMachine == null) {
                            throw new RuntimeException("Parse State Language failed, stateMachineId:"
                                    + stateMachine.getId() + ", name:" + stateMachine.getName());
                        }
                        stateMachine.setStartState(parsedStatMachine.getStartState());
                        stateMachine.getStates().putAll(parsedStatMachine.getStates());
                        item.setValue(stateMachine);
                        stateMachineMapById.put(stateMachine.getId(), item);
                    }
                }
            }
        }
        return item.getValue();
    }

    @Override
    public StateMachine getStateMachine(String stateMachineName, String tenantId, String version) {
        throw new UnsupportedOperationException("not implement yet");
    }

    @Override
    public void registerLocalStateMachine(StateMachine stateMachine) {
        String key = stateMachine.getName() + "_" + stateMachine.getTenantId();
        String id = stateMachine.getId();
        if (StringUtils.isBlank(id)) {
            throw new IllegalArgumentException("A local state machine must have a stable ID");
        }
        try (ResourceLock ignored = itemLock.obtain()) {
            if (getStateMachine(stateMachine.getName(), stateMachine.getTenantId()) != null
                    || getStateMachineById(id) != null) {
                throw new IllegalStateException("State machine already registered: " + stateMachine.getName());
            }
            Item item = new Item(stateMachine);
            item.local = true;
            stateMachineMapById.put(id, item);
            stateMachineMapByNameAndTenant.put(key, item);
        }
    }

    @Override
    public StateMachine registerStateMachine(StateMachine stateMachine) {
        try (ResourceLock ignored = itemLock.obtain()) {
            return registerStoredDefinition(stateMachine);
        }
    }

    private StateMachine registerStoredDefinition(StateMachine stateMachine) {
        String stateMachineName = stateMachine.getName();
        String tenantId = stateMachine.getTenantId();
        Item named = stateMachineMapByNameAndTenant.get(stateMachineName + "_" + tenantId);
        Item identified = stateMachine.getId() == null ? null : stateMachineMapById.get(stateMachine.getId());
        if ((named != null && named.local) || (identified != null && identified.local)) {
            throw new IllegalStateException("Cannot replace a local state machine: " + stateMachineName);
        }

        if (stateLangStore != null) {
            StateMachine oldStateMachine = stateLangStore.getLastVersionStateMachine(stateMachineName, tenantId);

            if (oldStateMachine != null) {
                byte[] oldBytesContent = null;
                byte[] bytesContent = null;
                try {
                    oldBytesContent = oldStateMachine.getContent().getBytes(charset);
                    bytesContent = stateMachine.getContent().getBytes(charset);
                } catch (UnsupportedEncodingException e) {
                    LOGGER.error(e.getMessage(), e);
                }
                if (Arrays.equals(bytesContent, oldBytesContent)
                        && stateMachine.getVersion() != null
                        && stateMachine.getVersion().equals(oldStateMachine.getVersion())) {

                    LOGGER.info("StateMachine[{}] is already exist a same version", stateMachineName);

                    stateMachine.setId(oldStateMachine.getId());
                    stateMachine.setGmtCreate(oldStateMachine.getGmtCreate());

                    Item item = new Item(stateMachine);
                    stateMachineMapByNameAndTenant.put(stateMachineName + "_" + tenantId, item);
                    stateMachineMapById.put(stateMachine.getId(), item);
                    return stateMachine;
                }
            }
            if (StringUtils.isBlank(stateMachine.getId())) {
                stateMachine.setId(seqGenerator.generate(DomainConstants.SEQ_ENTITY_STATE_MACHINE));
            }
            stateMachine.setGmtCreate(new Date());
            stateLangStore.storeStateMachine(stateMachine);
        }

        if (StringUtils.isBlank(stateMachine.getId())) {
            stateMachine.setId(seqGenerator.generate(DomainConstants.SEQ_ENTITY_STATE_MACHINE));
        }

        Item item = new Item(stateMachine);
        stateMachineMapByNameAndTenant.put(stateMachineName + "_" + tenantId, item);
        stateMachineMapById.put(stateMachine.getId(), item);
        return stateMachine;
    }

    @Override
    public void registerByResources(InputStream[] resourceAsStreamArray, String tenantId) throws IOException {
        for (InputStream resource : resourceAsStreamArray) {
            String json;
            try (InputStream is = resource) {
                json = IOUtils.toString(is, charset);
            }
            StateMachine stateMachine = StateMachineParserFactory.getStateMachineParser(jsonParserName)
                    .parse(json);
            if (stateMachine != null) {
                stateMachine.setContent(json);
                if (StringUtils.isBlank(stateMachine.getTenantId())) {
                    stateMachine.setTenantId(tenantId);
                }
                registerStateMachine(stateMachine);
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("===== StateMachine Loaded: \n{}", json);
                }
            }
        }
    }

    public void setStateLangStore(StateLangStore stateLangStore) {
        this.stateLangStore = stateLangStore;
    }

    public void setSeqGenerator(SeqGenerator seqGenerator) {
        this.seqGenerator = seqGenerator;
    }

    public String getCharset() {
        return charset;
    }

    public void setCharset(String charset) {
        this.charset = charset;
    }

    public String getDefaultTenantId() {
        return defaultTenantId;
    }

    public void setDefaultTenantId(String defaultTenantId) {
        this.defaultTenantId = defaultTenantId;
    }

    /**
     * @deprecated JSON serialization is configured globally through {@code json.serializerType}.
     */
    @Deprecated
    public String getJsonParserName() {
        return jsonParserName;
    }

    /**
     * @deprecated JSON serialization is configured globally through {@code json.serializerType}.
     */
    @Deprecated
    public void setJsonParserName(String jsonParserName) {
        this.jsonParserName = jsonParserName;
    }

    private static class Item {

        private StateMachine value;
        private boolean local;

        private Item() {}

        private Item(StateMachine value) {
            this.value = value;
        }

        public StateMachine getValue() {
            return value;
        }

        public void setValue(StateMachine value) {
            this.value = value;
        }
    }
}
