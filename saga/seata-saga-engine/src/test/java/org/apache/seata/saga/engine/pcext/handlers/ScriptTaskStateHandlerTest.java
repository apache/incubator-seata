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
package org.apache.seata.saga.engine.pcext.handlers;

import org.apache.seata.common.exception.FrameworkErrorCode;
import org.apache.seata.saga.engine.StateMachineConfig;
import org.apache.seata.saga.engine.config.AbstractStateMachineConfig;
import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.pcext.StateInstruction;
import org.apache.seata.saga.proctrl.impl.ProcessContextImpl;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.impl.ScriptTaskStateImpl;
import org.junit.jupiter.api.Test;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScriptTaskStateHandlerTest {

    @Test
    void defaultConfigurationRejectsScriptTaskBeforeEngineLookup() {
        StateMachineConfig config = mock(StateMachineConfig.class, CALLS_REAL_METHODS);
        ProcessContextImpl context = scriptContext(config);

        new ScriptTaskStateHandler().process(context);

        EngineExecutionException error =
                (EngineExecutionException) context.getVariable(DomainConstants.VAR_NAME_CURRENT_EXCEPTION);
        assertEquals(FrameworkErrorCode.ParameterRequired, error.getErrcode());
        verify(config, never()).getScriptEngineManager();
    }

    @Test
    void enabledScriptTaskStoresTheEngineResult() throws Exception {
        AbstractStateMachineConfig config = new AbstractStateMachineConfig() {};
        ScriptEngineManager manager = mock(ScriptEngineManager.class);
        ScriptEngine engine = mock(ScriptEngine.class);
        config.setEnableScriptTask(true);
        config.setScriptEngineManager(manager);
        when(manager.getEngineByName("groovy")).thenReturn(engine);
        when(engine.eval("1 + 2")).thenReturn(3);
        ProcessContextImpl context = scriptContext(config);

        new ScriptTaskStateHandler().process(context);

        assertEquals(3, context.getVariable(DomainConstants.VAR_NAME_OUTPUT_PARAMS));
    }

    private ProcessContextImpl scriptContext(StateMachineConfig config) {
        ScriptTaskStateImpl state = new ScriptTaskStateImpl();
        state.setScriptContent("1 + 2");
        StateInstruction instruction = new StateInstruction();
        instruction.setTemporaryState(state);
        ProcessContextImpl context = new ProcessContextImpl();
        context.setInstruction(instruction);
        context.setVariable(DomainConstants.VAR_NAME_STATEMACHINE_CONFIG, config);
        return context;
    }

    @Test
    void testValidateScriptSecurity_allowsNormalGroovyScript() {
        assertDoesNotThrow(() -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "a + b"));
    }

    @Test
    void testValidateScriptSecurity_allowsJavascript() {
        assertDoesNotThrow(() -> ScriptTaskStateHandler.validateScriptSecurity("js", "var x = 1 + 2; x;"));
    }

    @Test
    void testValidateScriptSecurity_blocksDisallowedScriptType() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("python", "print('hello')"));
    }

    @Test
    void testValidateScriptSecurity_allowsRuntimeException() {
        assertDoesNotThrow(
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "throw new RuntimeException('test')"));
    }

    @Test
    void testValidateScriptSecurity_blocksGroovyExecute() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "'whoami'.execute()"));
    }

    @Test
    void testValidateScriptSecurity_blocksProcessBuilder() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity(
                        "groovy", "new ProcessBuilder(['whoami']).start()"));
    }

    @Test
    void testValidateScriptSecurity_blocksClassForName() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "Class.forName('java.lang.Runtime')"));
    }

    @Test
    void testValidateScriptSecurity_blocksSystemExit() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "System.exit(0)"));
    }

    @Test
    void testValidateScriptSecurity_blocksFileAccess() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "new java.io.File('/etc/passwd').text"));
    }

    @Test
    void testValidateScriptSecurity_blocksNetworkAccess() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity(
                        "groovy", "new java.net.URL('http://evil.com').text"));
    }

    @Test
    void testValidateScriptSecurity_blocksGroovyShell() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "new GroovyShell().evaluate('1+1')"));
    }

    @Test
    void testValidateScriptSecurity_blocksClassLoader() {
        assertThrows(
                EngineExecutionException.class,
                () -> ScriptTaskStateHandler.validateScriptSecurity("groovy", "new ClassLoader(){}"));
    }
}
