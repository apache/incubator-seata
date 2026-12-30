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
package org.apache.seata.mockserver.controller;

import org.apache.seata.mockserver.MockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

class MockHelpControllerTest {

    private static ConfigurableApplicationContext context;
    private static int port;

    @BeforeAll
    static void startContext() {
        context = new SpringApplicationBuilder(MockServer.class).run("--server.port=0");
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    @AfterAll
    static void closeContext() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void health() throws IOException {
        Assertions.assertEquals("ok", request("GET", "/help/health"));
    }

    @Test
    void expectResult() throws IOException {
        Assertions.assertEquals("ok", request("POST", "/help/expect/result?xid=mock-help-xid&code=1"));
    }

    @Test
    void expectRetry() throws IOException {
        Assertions.assertEquals("ok", request("POST", "/help/expect/retry?xid=mock-help-xid&times=1"));
    }

    private static String request(String method, String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        try {
            connection.setRequestMethod(method);
            Assertions.assertEquals(200, connection.getResponseCode(), method + " " + path);
            try (InputStream in = connection.getInputStream()) {
                return StreamUtils.copyToString(in, StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }
}
