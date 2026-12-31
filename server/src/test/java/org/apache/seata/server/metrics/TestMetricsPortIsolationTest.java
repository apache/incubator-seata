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
package org.apache.seata.server.metrics;

import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.metrics.exporter.prometheus.PrometheusExporter;
import org.apache.seata.server.BaseSpringBootTest;
import org.junit.jupiter.api.Test;

import static org.apache.seata.common.DefaultValues.DEFAULT_PROMETHEUS_PORT;
import static org.apache.seata.core.constants.ConfigurationKeys.METRICS_EXPORTER_PROMETHEUS_PORT;
import static org.apache.seata.core.constants.ConfigurationKeys.METRICS_PREFIX;
import static org.apache.seata.core.constants.ConfigurationKeys.STORE_FILE_DIR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class TestMetricsPortIsolationTest extends BaseSpringBootTest {
    @Test
    void realExportersCanListenConcurrently() throws Exception {
        assertEquals(
                0,
                ConfigurationFactory.getInstance()
                        .getInt(METRICS_PREFIX + METRICS_EXPORTER_PROMETHEUS_PORT, DEFAULT_PROMETHEUS_PORT));
        try (PrometheusExporter first = new PrometheusExporter();
                PrometheusExporter second = new PrometheusExporter()) {
            assertNotSame(first, second);
        }
    }

    @Test
    void fileStorageUsesTheSurefireExecutionDirectory() {
        String directory = System.getProperty(STORE_FILE_DIR);
        if (directory != null) {
            assertFalse(directory.contains("${surefire.forkNumber}"));
            assertEquals(directory, ConfigurationFactory.getInstance().getConfig(STORE_FILE_DIR));
        }
    }
}
