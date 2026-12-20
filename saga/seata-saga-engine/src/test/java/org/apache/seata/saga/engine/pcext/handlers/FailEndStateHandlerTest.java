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

import org.apache.seata.saga.engine.pcext.StateInstruction;
import org.apache.seata.saga.proctrl.impl.ProcessContextImpl;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.impl.FailEndStateImpl;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class FailEndStateHandlerTest {
    @Test
    void omittedDetailsDoNotInsertNullOrKeepStaleErrors() {
        ProcessContextImpl context = new ProcessContextImpl();
        Map<String, Object> variables = new ConcurrentHashMap<>();
        context.setVariable(DomainConstants.VAR_NAME_STATEMACHINE_CONTEXT, variables);
        StateInstruction instruction = new StateInstruction();
        FailEndStateImpl state = new FailEndStateImpl();
        instruction.setTemporaryState(state);
        context.setInstruction(instruction);
        FailEndStateHandler handler = new FailEndStateHandler();

        state.setMessage("Declined");
        handler.process(context);
        assertEquals(Boolean.TRUE, context.getVariable(DomainConstants.VAR_NAME_FAIL_END_STATE_FLAG));
        assertEquals("Declined", variables.get(DomainConstants.VAR_NAME_STATEMACHINE_ERROR_MSG));
        assertFalse(variables.containsKey(DomainConstants.VAR_NAME_STATEMACHINE_ERROR_CODE));

        state.setMessage(null);
        state.setErrorCode("DECLINED");
        handler.process(context);
        assertEquals("DECLINED", variables.get(DomainConstants.VAR_NAME_STATEMACHINE_ERROR_CODE));
        assertFalse(variables.containsKey(DomainConstants.VAR_NAME_STATEMACHINE_ERROR_MSG));
    }
}
