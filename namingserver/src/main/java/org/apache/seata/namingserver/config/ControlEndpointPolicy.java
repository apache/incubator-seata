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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.HashSet;
import java.util.Set;

final class ControlEndpointPolicy {
    private final Set<InetSocketAddress> endpoints = new HashSet<>();

    ControlEndpointPolicy(String configured) {
        if (!configured.trim().isEmpty()) {
            for (String item : configured.split(",", -1)) {
                URI uri = URI.create("http://" + item.trim());
                if (!uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                    throw new IllegalArgumentException("Configure control endpoints as IP:port pairs");
                }
                endpoints.add(endpoint(uri));
            }
        }
    }

    void check(URI uri) {
        if (!endpoints.isEmpty()
                && (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        || !endpoints.contains(endpoint(uri)))) {
            throw new IllegalArgumentException("The control endpoint is outside the configured set");
        }
    }

    private static InetSocketAddress endpoint(URI uri) {
        String host = uri.getHost();
        if (host == null || host.contains("%") || uri.getRawUserInfo() != null || uri.getPort() <= 0) {
            throw new IllegalArgumentException("Each control endpoint must have a literal IP address and a port");
        }
        return new InetSocketAddress(InetAddress.ofLiteral(host), uri.getPort());
    }
}
