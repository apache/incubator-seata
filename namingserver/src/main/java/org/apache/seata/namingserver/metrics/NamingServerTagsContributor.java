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
import io.micrometer.common.KeyValues;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Custom tags contributor for HTTP server request metrics.
 * Adds Seata business dimensions (namespace, cluster, vgroup) to
 * http.server.requests metrics.
 */
@Component
@ConditionalOnProperty(name = "seata.namingserver.metrics.enabled", havingValue = "true")
public class NamingServerTagsContributor extends DefaultServerRequestObservationConvention {

    private static final String TAG_NAMESPACE = "namespace";
    private static final String TAG_CLUSTER = "cluster";
    private static final String TAG_VGROUP = "vgroup";
    private static final String UNKNOWN = "unknown";
    private static final int MAX_TAG_LENGTH = 256;
    private static final int MAX_TAG_COMBINATIONS = 1024;
    private static final KeyValues OTHER_TAGS = tags("__other__", "__other__", "__other__");

    private final Set<List<String>> observed = new HashSet<>();

    @Override
    public KeyValues getLowCardinalityKeyValues(ServerRequestObservationContext context) {
        String namespace = parameter(context, TAG_NAMESPACE, null);
        String cluster = parameter(context, TAG_CLUSTER, "clusterName");
        String vgroup = parameter(context, TAG_VGROUP, "group");
        return super.getLowCardinalityKeyValues(context).and(businessTags(namespace, cluster, vgroup));
    }

    private static String parameter(ServerRequestObservationContext context, String name, String alias) {
        String value = context.getCarrier().getParameter(name);
        if (value == null && alias != null) {
            value = context.getCarrier().getParameter(alias);
        }
        return value == null ? UNKNOWN : value;
    }

    private synchronized KeyValues businessTags(String namespace, String cluster, String vgroup) {
        if (namespace.length() > MAX_TAG_LENGTH
                || cluster.length() > MAX_TAG_LENGTH
                || vgroup.length() > MAX_TAG_LENGTH) {
            return OTHER_TAGS;
        }
        List<String> combination = List.of(namespace, cluster, vgroup);
        if (observed.size() < MAX_TAG_COMBINATIONS) {
            observed.add(combination);
        } else if (!observed.contains(combination)) {
            return OTHER_TAGS;
        }
        return tags(namespace, cluster, vgroup);
    }

    private static KeyValues tags(String namespace, String cluster, String vgroup) {
        return KeyValues.of(
                KeyValue.of(TAG_NAMESPACE, namespace),
                KeyValue.of(TAG_CLUSTER, cluster),
                KeyValue.of(TAG_VGROUP, vgroup));
    }
}
