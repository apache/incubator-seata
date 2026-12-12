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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ManagementTlsTest {
    @TempDir
    Path directory;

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
