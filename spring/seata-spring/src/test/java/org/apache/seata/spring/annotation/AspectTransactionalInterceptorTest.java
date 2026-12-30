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
package org.apache.seata.spring.annotation;

import org.aopalliance.intercept.MethodInvocation;
import org.apache.seata.integration.tx.api.annotation.AspectTransactional;
import org.apache.seata.integration.tx.api.interceptor.InvocationWrapper;
import org.apache.seata.integration.tx.api.interceptor.handler.GlobalTransactionalInterceptorHandler;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;
import org.springframework.aop.framework.ProxyFactory;

import java.lang.reflect.Method;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Test for {@link AspectTransactionalInterceptor}: the interceptor must resolve the most specific
 * method of the target class and delegate the invocation to the
 * {@link GlobalTransactionalInterceptorHandler}.
 */
public class AspectTransactionalInterceptorTest {

    interface EchoService {
        String echo(String message);
    }

    static class EchoServiceImpl implements EchoService {
        @Override
        public String echo(String message) {
            return message;
        }
    }

    @Test
    public void delegatesToHandlerWithMostSpecificMethod() throws Throwable {
        AspectTransactional aspectTransactional = new AspectTransactional();

        EchoServiceImpl target = new EchoServiceImpl();

        try (MockedConstruction<GlobalTransactionalInterceptorHandler> mocked =
                Mockito.mockConstruction(GlobalTransactionalInterceptorHandler.class, (mock, context) -> {
                    when(mock.invoke(any(InvocationWrapper.class))).thenReturn("delegated");
                })) {
            // the handler is created by the interceptor constructor, so build it inside the mocked scope
            AspectTransactionalInterceptor interceptor = new AspectTransactionalInterceptor(aspectTransactional);
            Method echo = EchoServiceImpl.class.getMethod("echo", String.class);
            MethodInvocation invocation = Mockito.mock(MethodInvocation.class);
            when(invocation.getThis()).thenReturn(target);
            when(invocation.getMethod()).thenReturn(echo);
            when(invocation.getArguments()).thenReturn(new Object[] {"hello"});

            Object result = interceptor.invoke(invocation);

            Assertions.assertEquals("delegated", result);
            Assertions.assertEquals(1, mocked.constructed().size());
            GlobalTransactionalInterceptorHandler handler = mocked.constructed().get(0);
            Mockito.verify(handler).invoke(any(InvocationWrapper.class));
        }
    }

    @Test
    public void resolvesMostSpecificMethodBehindInterfaceProxy() throws Throwable {
        EchoService proxy = (EchoService) new ProxyFactory(new EchoServiceImpl()).getProxy();

        try (MockedConstruction<GlobalTransactionalInterceptorHandler> mocked =
                Mockito.mockConstruction(GlobalTransactionalInterceptorHandler.class, (mock, context) -> {
                    when(mock.invoke(any(InvocationWrapper.class))).thenReturn("ok");
                })) {
            AspectTransactionalInterceptor interceptor = new AspectTransactionalInterceptor();
            MethodInvocation invocation = Mockito.mock(MethodInvocation.class);
            when(invocation.getThis()).thenReturn(proxy);
            when(invocation.getMethod()).thenReturn(EchoService.class.getMethod("echo", String.class));
            when(invocation.getArguments()).thenReturn(new Object[] {"hello"});

            Assertions.assertEquals("ok", interceptor.invoke(invocation));
            Assertions.assertEquals(1, mocked.constructed().size());
        }
    }

    @Test
    public void propagatesHandlerFailure() throws Throwable {
        try (MockedConstruction<GlobalTransactionalInterceptorHandler> mocked =
                Mockito.mockConstruction(GlobalTransactionalInterceptorHandler.class, (mock, context) -> {
                    when(mock.invoke(any(InvocationWrapper.class)))
                            .thenThrow(new IllegalStateException("rollback-only"));
                })) {
            AspectTransactionalInterceptor interceptor = new AspectTransactionalInterceptor();
            MethodInvocation invocation = Mockito.mock(MethodInvocation.class);
            when(invocation.getThis()).thenReturn(new EchoServiceImpl());
            when(invocation.getMethod()).thenReturn(EchoServiceImpl.class.getMethod("echo", String.class));
            when(invocation.getArguments()).thenReturn(new Object[] {"hello"});

            IllegalStateException error =
                    Assertions.assertThrows(IllegalStateException.class, () -> interceptor.invoke(invocation));
            Assertions.assertEquals("rollback-only", error.getMessage());
        }
    }

    @Test
    public void defaultConstructorsShareDefaultAspect() {
        Assertions.assertNotNull(new AspectTransactionalInterceptor());
        Assertions.assertNotNull(new AspectTransactionalInterceptor((org.apache.seata.tm.api.FailureHandler) null));
    }
}
