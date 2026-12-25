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

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;

/** Dedicated key and trust material for TC management connections. */
public final class ManagementTls {
    private static final String PREFIX = "seata.management.tls.";
    private final Set<String> administrators = new HashSet<>();
    private final SSLContext context;
    private final X509TrustManager trustManager;

    ManagementTls(Properties settings, Function<String, String> environment) throws Exception {
        for (String entry :
                settings.getProperty(PREFIX + "adminFingerprints", "").split(",")) {
            String fingerprint = entry.trim().replace(":", "").toLowerCase(Locale.ROOT);
            if (!fingerprint.isEmpty()) {
                if (!fingerprint.matches("[0-9a-f]{64}")) {
                    throw new IllegalArgumentException("Invalid TC administrator certificate SHA-256 fingerprint");
                }
                administrators.add(fingerprint);
            }
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        char[] password = password(environment, "SEATA_MANAGEMENT_KEY_PASSWORD");
        try {
            keys.init(loadStore(settings, "keyStore", password), password);
        } finally {
            Arrays.fill(password, '\0');
        }
        TrustManagerFactory trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        char[] trustPassword = password(environment, "SEATA_MANAGEMENT_TRUST_PASSWORD");
        try {
            trusts.init(loadStore(settings, "trustStore", trustPassword));
        } finally {
            Arrays.fill(trustPassword, '\0');
        }
        trustManager = (X509TrustManager) trusts.getTrustManagers()[0];
        context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trusts.getTrustManagers(), null);
    }

    private static KeyStore loadStore(Properties settings, String property, char[] password) throws Exception {
        String file = settings.getProperty(PREFIX + property);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Missing " + PREFIX + property);
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Paths.get(file))) {
            store.load(in, password);
        }
        return store;
    }

    private static char[] password(Function<String, String> environment, String variable) {
        String value = environment.apply(variable);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Missing " + variable);
        }
        return value.toCharArray();
    }

    private static class Holder {
        private static final ManagementTls INSTANCE = load();

        private static ManagementTls load() {
            try {
                return new ManagementTls(System.getProperties(), System::getenv);
            } catch (Exception e) {
                throw new IllegalStateException("Unable to initialize TC management TLS", e);
            }
        }
    }

    public static boolean enabled() {
        return flag("enabled");
    }

    public static boolean namingRegistrationEnabled() {
        return flag("namingRegistrationEnabled");
    }

    private static boolean flag(String key) {
        String value = System.getProperty(PREFIX + key, "false");
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("Expected true or false for " + PREFIX + key);
        }
        return Boolean.parseBoolean(value);
    }

    public static String scheme() {
        return enabled() ? "https" : "http";
    }

    public static ManagementTls current() {
        return Holder.INSTANCE;
    }

    public boolean isAdministrator(String fingerprint) {
        return administrators.contains(fingerprint);
    }

    public SSLContext context() {
        return context;
    }

    public X509TrustManager trustManager() {
        return trustManager;
    }
}
