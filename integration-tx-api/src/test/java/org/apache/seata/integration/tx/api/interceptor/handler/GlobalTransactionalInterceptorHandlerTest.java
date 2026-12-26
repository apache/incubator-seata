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
package org.apache.seata.integration.tx.api.interceptor.handler;

import org.apache.seata.integration.tx.api.annotation.AspectTransactional;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class GlobalTransactionalInterceptorHandlerTest {

    @Test
    void onlyStandaloneDefaultHandlersCanBeShared() {
        // Exercise the real reuse checks without registering configuration listeners.
        GlobalTransactionalInterceptorHandler handler =
                mock(GlobalTransactionalInterceptorHandler.class, CALLS_REAL_METHODS);
        assertTrue(handler.isReusable());
        handler.setNextProxyInvocationHandler(mock(ProxyInvocationHandler.class));
        assertFalse(handler.isReusable());

        GlobalTransactionalInterceptorHandler configured =
                mock(GlobalTransactionalInterceptorHandler.class, CALLS_REAL_METHODS);
        configured.aspectTransactional = new AspectTransactional();
        assertFalse(configured.isReusable());
        assertFalse(mock(CustomHandler.class, CALLS_REAL_METHODS).isReusable());
    }

    private static class CustomHandler extends GlobalTransactionalInterceptorHandler {
        CustomHandler() {
            super(null, Collections.emptySet());
        }
    }
}
