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
package io.seata.saga.engine.impl;

import io.seata.saga.engine.StateMachineConfig;
import io.seata.saga.engine.expression.ExpressionFactoryManager;
import io.seata.saga.engine.repo.StateLogRepository;
import io.seata.saga.engine.repo.StateMachineRepository;
import io.seata.saga.engine.store.StateLogStore;
import io.seata.saga.engine.store.impl.StateLogStoreImpl;
import io.seata.saga.statelang.domain.StateInstance;
import io.seata.saga.statelang.domain.StateMachine;
import io.seata.saga.statelang.domain.StateMachineInstance;
import io.seata.saga.statelang.domain.impl.StateInstanceImpl;
import io.seata.saga.statelang.domain.impl.StateMachineImpl;
import io.seata.saga.statelang.domain.impl.StateMachineInstanceImpl;
import org.apache.seata.saga.engine.expression.ExpressionResolver;
import org.apache.seata.saga.engine.invoker.ServiceInvokerManager;
import org.apache.seata.saga.engine.sequence.SeqGenerator;
import org.apache.seata.saga.engine.store.StateLangStore;
import org.apache.seata.saga.engine.strategy.StatusDecisionStrategy;
import org.apache.seata.saga.proctrl.eventing.impl.ProcessCtrlEventPublisher;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import javax.script.ScriptEngineManager;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Collectors;

/**
 * Default state machine configuration
 */
@Deprecated
public class DefaultStateMachineConfig implements StateMachineConfig, ApplicationContextAware, InitializingBean {

    private final org.apache.seata.saga.engine.impl.DefaultStateMachineConfig actual;

    private ExpressionFactoryManager expressionFactoryManager;

    private ExpressionResolver expressionResolver;

    public DefaultStateMachineConfig() {
        this.actual = new org.apache.seata.saga.engine.impl.DefaultStateMachineConfig();
    }

    private DefaultStateMachineConfig(org.apache.seata.saga.engine.impl.DefaultStateMachineConfig actual) {
        this.actual = actual;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        actual.afterPropertiesSet();
    }

    @Override
    public StateLogStore getStateLogStore() {
        org.apache.seata.saga.engine.store.StateLogStore stateLogStore = actual.getStateLogStore();
        if (stateLogStore == null) {
            return null;
        }

        return StateLogStoreImpl.wrap(actual.getStateLogStore());
    }

    public void setStateLogStore(StateLogStore stateLogStore) {
        if (stateLogStore == null) {
            actual.setStateLogStore(null);
        } else {
            actual.setStateLogStore(((StateLogStoreImpl) stateLogStore).unwrap());
        }
    }

    @Override
    public StateLangStore getStateLangStore() {
        return actual.getStateLangStore();
    }

    public void setStateLangStore(StateLangStore stateLangStore) {
        actual.setStateLangStore(stateLangStore);
    }

    /**
     * this method will return a {@link ExpressionFactoryManager} which is wrapped from {@link org.apache.seata.saga.engine.expression.ExpressionFactoryManager}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public ExpressionFactoryManager getExpressionFactoryManager() {
        if (expressionFactoryManager == null) {
            expressionFactoryManager = ExpressionFactoryManager.wrap(actual.getExpressionFactoryManager());
        }
        return expressionFactoryManager;
    }

    public void setExpressionFactoryManager(ExpressionFactoryManager expressionFactoryManager) {
        this.expressionFactoryManager = expressionFactoryManager;
        this.expressionResolver.setExpressionFactoryManager(expressionFactoryManager.unwrap());
    }

    /**
     * fix setExpressionFactoryManager NPE issue
     * @param expressionResolver
     */
    public void setExpressionResolver(ExpressionResolver expressionResolver) {
        this.expressionResolver = expressionResolver;
        this.actual.setExpressionResolver(expressionResolver);
    }

    /**
     * this method will return a {@link ExpressionResolver} which is wrapped from {@link org.apache.seata.saga.engine.expression.ExpressionResolver}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public ExpressionResolver getExpressionResolver() {
        return actual.getExpressionResolver();
    }

    /**
     * this method will return a {@link ServiceInvokerManager} which is wrapped from {@link org.apache.seata.saga.engine.invoker.ServiceInvokerManager}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public String getCharset() {
        return actual.getCharset();
    }

    public void setCharset(String charset) {
        actual.setCharset(charset);
    }

    /**
     * this method will return a {@link StateMachineRepository} which is wrapped from {@link org.apache.seata.saga.engine.repo.StateMachineRepository}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public StateMachineRepository getStateMachineRepository() {
        org.apache.seata.saga.engine.repo.StateMachineRepository repository = actual.getStateMachineRepository();
        if (repository instanceof StateMachineRepository) {
            return (StateMachineRepository) repository;
        }

        return new StateMachineRepository() {
            @Override
            public StateMachine getStateMachineById(String stateMachineId) {
                org.apache.seata.saga.statelang.domain.StateMachine stateMachine =
                        repository.getStateMachineById(stateMachineId);
                return StateMachineImpl.wrap(stateMachine);
            }

            @Override
            public StateMachine getStateMachine(String stateMachineName, String tenantId) {
                org.apache.seata.saga.statelang.domain.StateMachine stateMachine =
                        repository.getStateMachine(stateMachineName, tenantId);
                return StateMachineImpl.wrap(stateMachine);
            }

            @Override
            public StateMachine getStateMachine(String stateMachineName, String tenantId, String version) {
                org.apache.seata.saga.statelang.domain.StateMachine stateMachine =
                        repository.getStateMachine(stateMachineName, tenantId, version);
                return StateMachineImpl.wrap(stateMachine);
            }

            @Override
            public StateMachine registerStateMachine(StateMachine stateMachine) {
                org.apache.seata.saga.statelang.domain.StateMachine unwrap = ((StateMachineImpl) stateMachine).unwrap();
                repository.registerStateMachine(unwrap);
                return stateMachine;
            }

            @Override
            public void registerByResources(InputStream[] resourceAsStreamArray, String tenantId) throws IOException {
                repository.registerByResources(resourceAsStreamArray, tenantId);
            }
        };
    }

    public void setStateMachineRepository(
            org.apache.seata.saga.engine.repo.StateMachineRepository stateMachineRepository) {
        actual.setStateMachineRepository(stateMachineRepository);
    }

    /**
     * this method will return a {@link StatusDecisionStrategy} which is wrapped from {@link org.apache.seata.saga.engine.strategy.StatusDecisionStrategy}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public StatusDecisionStrategy getStatusDecisionStrategy() {
        return actual.getStatusDecisionStrategy();
    }

    public void setStatusDecisionStrategy(StatusDecisionStrategy statusDecisionStrategy) {
        actual.setStatusDecisionStrategy(statusDecisionStrategy);
    }

    @SuppressWarnings("lgtm[java/unsafe-double-checked-locking]")
    @Override
    public SeqGenerator getSeqGenerator() {
        return actual.getSeqGenerator();
    }

    public void setSeqGenerator(SeqGenerator seqGenerator) {
        actual.setSeqGenerator(seqGenerator);
    }

    /**
     * this method will return a {@link ProcessCtrlEventPublisher} which is wrapped from {@link org.apache.seata.saga.proctrl.eventing.impl.ProcessCtrlEventPublisher}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public ProcessCtrlEventPublisher getProcessCtrlEventPublisher() {
        return actual.getProcessCtrlEventPublisher();
    }

    /**
     * this method will return a {@link ProcessCtrlEventPublisher} which is wrapped from {@link org.apache.seata.saga.proctrl.eventing.impl.ProcessCtrlEventPublisher}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public ProcessCtrlEventPublisher getAsyncProcessCtrlEventPublisher() {
        return actual.getAsyncProcessCtrlEventPublisher();
    }

    public void setAsyncProcessCtrlEventPublisher(ProcessCtrlEventPublisher asyncProcessCtrlEventPublisher) {
        actual.setAsyncProcessCtrlEventPublisher(asyncProcessCtrlEventPublisher);
    }

    public ApplicationContext getApplicationContext() {
        return actual.getApplicationContext();
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        actual.setApplicationContext(applicationContext);
    }

    @Override
    public ThreadPoolExecutor getThreadPoolExecutor() {
        return actual.getThreadPoolExecutor();
    }

    public void setThreadPoolExecutor(ThreadPoolExecutor threadPoolExecutor) {
        actual.setThreadPoolExecutor(threadPoolExecutor);
    }

    @Override
    public boolean isEnableAsync() {
        return actual.isEnableAsync();
    }

    public void setEnableAsync(boolean enableAsync) {
        actual.setEnableAsync(enableAsync);
    }

    /**
     * this method will return a {@link StateLogRepository} which is wrapped from {@link org.apache.seata.saga.engine.repo.StateLogRepository}
     * notice: This method cannot be referenced in the normal process of saga. The method here is only for
     * compatibility interfaces {@link io.seata.saga.engine.StateMachineConfig} public methods.
     */
    @Override
    public StateLogRepository getStateLogRepository() {
        org.apache.seata.saga.engine.repo.StateLogRepository repository = actual.getStateLogRepository();
        if (repository instanceof StateLogRepository) {
            return (StateLogRepository) repository;
        }
        return new StateLogRepository() {
            @Override
            public StateMachineInstance getStateMachineInstance(String stateMachineInstanceId) {
                return StateMachineInstanceImpl.wrap(repository.getStateMachineInstance(stateMachineInstanceId));
            }

            @Override
            public StateMachineInstance getStateMachineInstanceByBusinessKey(String businessKey, String tenantId) {
                return StateMachineInstanceImpl.wrap(
                        repository.getStateMachineInstanceByBusinessKey(businessKey, tenantId));
            }

            @Override
            public List<StateMachineInstance> queryStateMachineInstanceByParentId(String parentId) {
                return repository.queryStateMachineInstanceByParentId(parentId).stream()
                        .map(StateMachineInstanceImpl::wrap)
                        .collect(Collectors.toList());
            }

            @Override
            public StateInstance getStateInstance(String stateInstanceId, String machineInstId) {
                return StateInstanceImpl.wrap(repository.getStateInstance(stateInstanceId, machineInstId));
            }

            @Override
            public List<StateInstance> queryStateInstanceListByMachineInstanceId(String stateMachineInstanceId) {
                return repository.queryStateInstanceListByMachineInstanceId(stateMachineInstanceId).stream()
                        .map(StateInstanceImpl::wrap)
                        .collect(Collectors.toList());
            }
        };
    }

    public void setStateLogRepository(org.apache.seata.saga.engine.repo.StateLogRepository stateLogRepository) {
        actual.setStateLogRepository(stateLogRepository);
    }

    public void setSyncProcessCtrlEventPublisher(ProcessCtrlEventPublisher syncProcessCtrlEventPublisher) {
        actual.setSyncProcessCtrlEventPublisher(syncProcessCtrlEventPublisher);
    }

    public void setAutoRegisterResources(boolean autoRegisterResources) {
        actual.setAutoRegisterResources(autoRegisterResources);
    }

    public void setResources(String[] resources) {
        actual.setResources(resources);
    }

    @Override
    public ServiceInvokerManager getServiceInvokerManager() {
        return actual.getServiceInvokerManager();
    }

    public void setServiceInvokerManager(ServiceInvokerManager serviceInvokerManager) {
        actual.setServiceInvokerManager(serviceInvokerManager);
    }

    @Override
    public String getDefaultTenantId() {
        return actual.getDefaultTenantId();
    }

    public void setDefaultTenantId(String defaultTenantId) {
        actual.setDefaultTenantId(defaultTenantId);
    }

    @Override
    public int getTransOperationTimeout() {
        return actual.getTransOperationTimeout();
    }

    public void setTransOperationTimeout(int transOperationTimeout) {
        actual.setTransOperationTimeout(transOperationTimeout);
    }

    @Override
    public int getServiceInvokeTimeout() {
        return actual.getServiceInvokeTimeout();
    }

    public void setServiceInvokeTimeout(int serviceInvokeTimeout) {
        actual.setServiceInvokeTimeout(serviceInvokeTimeout);
    }

    @Override
    public ScriptEngineManager getScriptEngineManager() {
        return actual.getScriptEngineManager();
    }

    @Override
    public boolean isEnableScriptTask() {
        return actual.isEnableScriptTask();
    }

    public void setEnableScriptTask(boolean enableScriptTask) {
        actual.setEnableScriptTask(enableScriptTask);
    }

    public void setScriptEngineManager(ScriptEngineManager scriptEngineManager) {
        actual.setScriptEngineManager(scriptEngineManager);
    }

    /**
     * @deprecated JSON serialization is configured globally through {@code json.serializerType}.
     */
    @Deprecated
    public String getSagaJsonParser() {
        return actual.getSagaJsonParser();
    }

    /**
     * @deprecated JSON serialization is configured globally through {@code json.serializerType}.
     */
    @Deprecated
    public void setSagaJsonParser(String sagaJsonParser) {
        actual.setSagaJsonParser(sagaJsonParser);
    }

    public boolean isSagaRetryPersistModeUpdate() {
        return actual.isSagaRetryPersistModeUpdate();
    }

    public void setSagaRetryPersistModeUpdate(boolean sagaRetryPersistModeUpdate) {
        actual.setSagaRetryPersistModeUpdate(sagaRetryPersistModeUpdate);
    }

    public boolean isSagaCompensatePersistModeUpdate() {
        return actual.isSagaCompensatePersistModeUpdate();
    }

    public void setSagaCompensatePersistModeUpdate(boolean sagaCompensatePersistModeUpdate) {
        actual.setSagaCompensatePersistModeUpdate(sagaCompensatePersistModeUpdate);
    }

    public static DefaultStateMachineConfig wrap(org.apache.seata.saga.engine.impl.DefaultStateMachineConfig target) {
        return new DefaultStateMachineConfig(target);
    }

    public org.apache.seata.saga.engine.impl.DefaultStateMachineConfig unwrap() {
        return actual;
    }
}
