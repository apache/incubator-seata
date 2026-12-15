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
package org.apache.seata.namingserver.metrics;

import io.micrometer.common.KeyValue;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NamingServerTagsContributorTest {

    private final NamingServerTagsContributor contributor = new NamingServerTagsContributor();

    @Test
    void groupsNewCombinationsAfterLimitAndKeepsKnownOnes() {
        for (int i = 0; i < 1024; i++) {
            assertEquals("cluster-" + i, observed("cluster-" + i).get("cluster"));
        }
        Map<String, String> overflow = observed("additional");
        assertEquals("__other__", overflow.get("namespace"));
        assertEquals("__other__", overflow.get("cluster"));
        assertEquals("__other__", overflow.get("vgroup"));
        assertEquals("cluster-0", observed("cluster-0").get("cluster"));
    }

    @Test
    void groupsOversizedTagsBeforeAdmission() {
        assertEquals("__other__", observed("x".repeat(257)).get("cluster"));
        assertEquals("unknown", observed("cluster").get("namespace"));
    }

    private Map<String, String> observed(String cluster) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setParameter("clusterName", cluster);
        return contributor
                .getLowCardinalityKeyValues(new ServerRequestObservationContext(request, new MockHttpServletResponse()))
                .stream()
                .collect(Collectors.toMap(KeyValue::getKey, KeyValue::getValue));
    }
}
