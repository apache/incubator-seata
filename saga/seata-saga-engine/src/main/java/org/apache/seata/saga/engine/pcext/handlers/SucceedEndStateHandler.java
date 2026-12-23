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

import org.apache.seata.saga.engine.exception.EngineExecutionException;
import org.apache.seata.saga.engine.pcext.BooleanChoiceState;
import org.apache.seata.saga.engine.pcext.StateHandler;
import org.apache.seata.saga.proctrl.ProcessContext;
import org.apache.seata.saga.statelang.domain.DomainConstants;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.State;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachine;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;

/**
 * SucceedEndState Handler
 *
 */
public class SucceedEndStateHandler implements StateHandler {

    @Override
    public void process(ProcessContext context) throws EngineExecutionException {
        StateMachineInstance instance =
                (StateMachineInstance) context.getVariable(DomainConstants.VAR_NAME_STATEMACHINE_INST);
        StateMachine machine = instance.getStateMachine();
        if (!DomainConstants.STATE_MACHINE_TYPE_JAVA.equals(machine.getType())) {
            return;
        }
        // Only a completed alternative path handles a negative result. Retain FA and the original
        // output on the step, including after a restart. Do not suppress exceptions or unknowns.
        for (StateInstance step : instance.getStateList()) {
            if (step.getStatus() != ExecutionStatus.FA || step.isForCompensation()) {
                continue;
            }
            State source = machine.getState(step.getName());
            State next = source == null || source.getNext() == null ? null : machine.getState(source.getNext());
            if (next instanceof BooleanChoiceState
                    && Boolean.FALSE.equals(((BooleanChoiceState) next).resultOf(step))) {
                step.setIgnoreStatus(true);
            }
        }
    }
}
