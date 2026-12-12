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
package org.apache.seata.common.util;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import javax.net.ssl.SSLParameters;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class ManagementTlsTest {
    @TempDir
    Path directory;

    @Test
    void validateIndependentlySwitchableModes() {
        String management = "seata.management.tls.enabled";
        String registration = "seata.management.tls.namingRegistrationEnabled";
        String previous = System.getProperty(management);
        String priorRegistration = System.getProperty(registration);
        try {
            System.clearProperty(management);
            System.setProperty(registration, "true");
            assertEquals("http", ManagementTls.scheme());
            assertTrue(ManagementTls.namingRegistrationEnabled());
            System.setProperty(management, "TRUE");
            System.setProperty(registration, "false");
            assertEquals("https", ManagementTls.scheme());
            assertFalse(ManagementTls.namingRegistrationEnabled());
            System.setProperty(management, "invalid");
            assertThrows(IllegalArgumentException.class, ManagementTls::enabled);
        } finally {
            if (previous == null) {
                System.clearProperty(management);
            } else {
                System.setProperty(management, previous);
            }
            if (priorRegistration == null) {
                System.clearProperty(registration);
            } else {
                System.setProperty(registration, priorRegistration);
            }
        }
    }

    @Test
    void namingAndDiscoveryClientsPresentTheirIdentityAndKeepRequestFormats() throws Exception {
        Path file = directory.resolve("peer.p12");
        String password = "temporary-store";
        Process keytool = new ProcessBuilder(
                        Paths.get(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "local",
                        "-keyalg",
                        "RSA",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=IP:127.0.0.1",
                        "-keystore",
                        file.toString(),
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        password,
                        "-keypass",
                        password,
                        "-validity",
                        "1",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(keytool.waitFor(45, TimeUnit.SECONDS));
            assertEquals(0, keytool.exitValue());
        } finally {
            keytool.destroyForcibly();
        }
        Properties props = new Properties();
        props.setProperty("seata.management.tls.keyStore", file.toString());
        props.setProperty("seata.management.tls.trustStore", file.toString());
        ManagementTls tls = new ManagementTls(props, key -> password);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.context()) {
            @Override
            public void configure(HttpsParameters connection) {
                SSLParameters parameters = getSSLContext().getDefaultSSLParameters();
                parameters.setNeedClientAuth(true);
                connection.setSSLParameters(parameters);
            }
        });
        server.createContext("/metadata", exchange -> {
            HttpsExchange peer = (HttpsExchange) exchange;
            peer.getSSLSession().getPeerPrincipal();
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = peer.getRequestBody().read(buffer)) != -1) {
                body.write(buffer, 0, count);
            }
            String text = peer.getRequestMethod() + " " + peer.getRequestURI() + " " + body.toString("UTF-8");
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            peer.sendResponseHeaders(200, bytes.length);
            peer.getResponseBody().write(bytes);
            peer.close();
        });
        server.start();
        String url = "https://127.0.0.1:" + server.getAddress().getPort() + "/metadata";
        try (MockedStatic<ManagementTls> mode = mockStatic(ManagementTls.class)) {
            mode.when(ManagementTls::current).thenReturn(tls);
            try (Response result =
                    HttpClientUtil.managementRequest(url, Collections.singletonMap("group", "g"), null, 7822, false)) {
                assertEquals("GET /metadata?group=g ", result.body().string());
            }
            try (Response result = HttpClientUtil.managementRequest(
                    url,
                    Collections.singletonMap("group", "g"),
                    Collections.singletonMap("Content-Type", "application/x-www-form-urlencoded"),
                    7822,
                    true)) {
                assertEquals("POST /metadata group=g", result.body().string());
            }
            try (Response result = HttpClientUtil.managementPost(url, "{}", null, 7822)) {
                assertEquals("POST /metadata {}", result.body().string());
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> HttpClientUtil.managementPost("http://localhost", "", null, 7822));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readsDedicatedStoresAndMatchesOnlyConfiguredAdministrators() throws Exception {
        String password = "unit-test";
        Path store = directory.resolve("fixture.p12");
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, null);
        try (OutputStream stream = Files.newOutputStream(store)) {
            empty.store(stream, password.toCharArray());
        }
        Properties settings = new Properties();
        settings.setProperty("seata.management.tls.keyStore", store.toString());
        settings.setProperty("seata.management.tls.trustStore", store.toString());
        String hex = String.join("", java.util.Collections.nCopies(32, "ab"));
        settings.setProperty(
                "seata.management.tls.adminFingerprints", String.join(":", java.util.Collections.nCopies(32, "AB")));
        ManagementTls tls = new ManagementTls(settings, key -> password);
        assertNotNull(tls.context().getSocketFactory());
        assertNotNull(tls.trustManager());
        assertTrue(tls.isAdministrator(hex));
        assertFalse(tls.isAdministrator(""));
        settings.remove("seata.management.tls.adminFingerprints");
        assertFalse(new ManagementTls(settings, key -> password).isAdministrator(hex));
        assertThrows(IllegalArgumentException.class, () -> new ManagementTls(settings, key -> null));
        settings.remove("seata.management.tls.trustStore");
        assertThrows(IllegalArgumentException.class, () -> new ManagementTls(settings, key -> password));
        settings.setProperty("seata.management.tls.adminFingerprints", "incomplete");
        assertThrows(IllegalArgumentException.class, () -> new ManagementTls(settings, key -> password));
    }
}
