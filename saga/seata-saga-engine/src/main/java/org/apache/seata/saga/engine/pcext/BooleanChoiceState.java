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
package org.apache.seata.saga.engine.pcext;

import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.impl.ChoiceStateImpl;

import java.util.Arrays;

/**
 * A Java boolean condition uses the preceding invocation as its only input. Never take a
 * decision from caller-supplied variables or stale end parameters on a recovered instance.
 */
public final class BooleanChoiceState extends ChoiceStateImpl {
    private final String source;

    public BooleanChoiceState(String source, String whenTrue, String whenFalse) {
        this.source = source;
        setChoices(Arrays.asList(branch(true, whenTrue), branch(false, whenFalse)));
    }

    private static ChoiceImpl branch(boolean value, String target) {
        ChoiceImpl choice = new ChoiceImpl();
        choice.setExpression("#root == " + value);
        choice.setNext(target);
        return choice;
    }

    /** Missing or inconsistent evidence must match neither arm. */
    public Boolean resultOf(StateInstance step) {
        if (step == null
                || !source.equals(step.getName())
                || step.getException() != null
                || !(step.getOutputParams() instanceof Boolean)) {
            return null;
        }
        Boolean result = (Boolean) step.getOutputParams();
        return step.getStatus() == (result ? ExecutionStatus.SU : ExecutionStatus.FA) ? result : null;
    }
}
