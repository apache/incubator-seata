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
package org.apache.seata.namingserver.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.seata.common.util.ManagementTls;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.security.cert.X509Certificate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NamingRegistrationAccessTest {
    @Test
    void legacyRegistrationsRemainAvailableUntilEnabled() {
        NamingRegistrationAccess policy = new NamingRegistrationAccess();
        InterceptorRegistry registry = mock(InterceptorRegistry.class);
        InterceptorRegistration registration = mock(InterceptorRegistration.class);
        try (MockedStatic<ManagementTls> mode = mockStatic(ManagementTls.class)) {
            policy.addInterceptors(registry);
            verifyNoInteractions(registry);
            mode.when(ManagementTls::namingRegistrationEnabled).thenReturn(true);
            when(registry.addInterceptor(policy)).thenReturn(registration);
            policy.addInterceptors(registry);
            verify(registration)
                    .addPathPatterns(
                            "/naming/v1/register",
                            "/naming/v1/batchRegister",
                            "/naming/v1/unregister",
                            "/api/v1/naming/register",
                            "/api/v1/naming/batchRegister",
                            "/api/v1/naming/unregister");
        }
    }

    @Test
    void matchesTheTransportCertificateForRegistration() throws Exception {
        NamingRegistrationAccess policy = new NamingRegistrationAccess();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        assertFalse(policy.preHandle(request, response, null));
        when(request.isSecure()).thenReturn(true);
        assertFalse(policy.preHandle(request, response, null));
        X509Certificate peer = mock(X509Certificate.class);
        when(peer.getEncoded()).thenReturn(new byte[0]);
        when(request.getAttribute("jakarta.servlet.request.X509Certificate")).thenReturn(new X509Certificate[] {peer});
        ManagementTls settings = mock(ManagementTls.class);
        try (MockedStatic<ManagementTls> mode = mockStatic(ManagementTls.class)) {
            mode.when(ManagementTls::current).thenReturn(settings);
            assertFalse(policy.preHandle(request, response, null));
            when(settings.isAdministrator("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
                    .thenReturn(true);
            assertTrue(policy.preHandle(request, response, null));
        }
    }
}
