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

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ControlEndpointPolicyTest {
    @Test
    void originalClientFactoryCallsAnExistingEndpointWithDefaultSettings() throws Exception {
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/metadata", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            RestClient client = new WebConfig().restClient(RestClient.builder());
            org.junit.jupiter.api.Assertions.assertEquals(
                    204,
                    client.get()
                            .uri("http://localhost:" + server.getAddress().getPort() + "/metadata")
                            .retrieve()
                            .toBodilessEntity()
                            .getStatusCode()
                            .value());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredClientChecksTheDestinationBeforeConnecting() {
        WebConfig config = new WebConfig();
        org.springframework.test.util.ReflectionTestUtils.setField(
                config, "allowedControlEndpoints", "192.0.2.10:8091");
        RestClient client = config.restClient(RestClient.builder());
        RestClientException error = assertThrows(RestClientException.class, () -> client.get()
                .uri("http://tc.example:8091/metadata")
                .retrieve()
                .toBodilessEntity());
        org.junit.jupiter.api.Assertions.assertInstanceOf(IllegalArgumentException.class, error.getCause());
    }

    @Test
    void compareLiteralHostAndPort() {
        ControlEndpointPolicy policy = new ControlEndpointPolicy("192.0.2.10:8091, [2001:db8::1]:8092");
        assertDoesNotThrow(() -> policy.check(URI.create("http://192.0.2.10:8091/metadata")));
        assertDoesNotThrow(() -> policy.check(URI.create("http://[2001:db8:0:0:0:0:0:1]:8092/metadata")));
        assertThrows(IllegalArgumentException.class, () -> policy.check(URI.create("http://192.0.2.10:8092/metadata")));
        assertThrows(
                IllegalArgumentException.class, () -> policy.check(URI.create("http://other.example:8091/metadata")));
        assertThrows(
                IllegalArgumentException.class, () -> policy.check(URI.create("http://user@192.0.2.10:8091/metadata")));
    }

    @Test
    void rejectInvalidConfigurationAndPreserveEmptyDefault() {
        assertThrows(IllegalArgumentException.class, () -> new ControlEndpointPolicy("192.0.2.10"));
        assertThrows(IllegalArgumentException.class, () -> new ControlEndpointPolicy("tc.example:8091"));
        assertThrows(IllegalArgumentException.class, () -> new ControlEndpointPolicy("192.0.2.10:8091,"));
        assertDoesNotThrow(() -> new ControlEndpointPolicy("").check(URI.create("http://tc.example:8091/metadata")));
    }
}
