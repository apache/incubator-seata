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

import org.apache.seata.metrics.Id;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Keeps a stable set of labelled series for one meter over a subscriber's lifetime. */
final class MeterSeries {
    private static final int MAX_LABEL_LENGTH = 256;
    private static final String OTHER = "__other__";

    private final Id template;
    private final String[] labelNames;
    private final int limit;
    private final Map<List<String>, Id> admitted = new HashMap<>();
    private final Id overflow;

    MeterSeries(Id template, String[] labelNames, int limit) {
        this.template = template;
        this.labelNames = labelNames;
        this.limit = limit;
        String[] values = new String[labelNames.length];
        Arrays.fill(values, OTHER);
        this.overflow = newId(values);
    }

    synchronized Id resolve(String... values) {
        for (String value : values) {
            if (value != null && value.length() > MAX_LABEL_LENGTH) {
                return overflow;
            }
        }
        List<String> key = Arrays.asList(values);
        Id existing = admitted.get(key);
        if (existing != null) {
            return existing;
        }
        if (admitted.size() >= limit) {
            return overflow;
        }
        Id id = newId(values);
        admitted.put(key, id);
        return id;
    }

    private Id newId(String[] values) {
        Id id = new Id(template.getName()).withTag(template.getTags());
        for (int i = 0; i < labelNames.length; i++) {
            id.withTag(labelNames[i], values[i]);
        }
        return id;
    }
}
