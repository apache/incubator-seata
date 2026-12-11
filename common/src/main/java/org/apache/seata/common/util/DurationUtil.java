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

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DurationUtil {

    public static final Duration DEFAULT_DURATION = Duration.ofMillis(-1);

    public static final String DAY_UNIT = "d";
    public static final String HOUR_UNIT = "h";
    public static final String MINUTE_UNIT = "m";
    public static final String SECOND_UNIT = "s";
    public static final String MILLIS_SECOND_UNIT = "ms";

    private static final Pattern SIMPLE = Pattern.compile("^([\\+\\-]?\\d+)([a-zA-Z]{1,2})$");
    private static final Pattern ISO8601 = Pattern.compile("^[\\+\\-]?P.*$");

    public static Duration parse(String str) {
        if (StringUtils.isBlank(str)) {
            return DEFAULT_DURATION;
        }

        String value = str.trim();

        Matcher simpleMatcher = SIMPLE.matcher(value);
        if (simpleMatcher.matches()) {
            long amount;
            try {
                amount = Long.parseLong(simpleMatcher.group(1));
            } catch (NumberFormatException e) {
                throw new UnsupportedOperationException("\"" + str + "\" can't parse to Duration", e);
            }
            String unit = simpleMatcher.group(2).toLowerCase(Locale.ROOT);
            try {
                switch (unit) {
                    case MILLIS_SECOND_UNIT:
                        return Duration.ofMillis(amount);
                    case DAY_UNIT:
                        return Duration.ofDays(amount);
                    case HOUR_UNIT:
                        return Duration.ofHours(amount);
                    case MINUTE_UNIT:
                        return Duration.ofMinutes(amount);
                    case SECOND_UNIT:
                        return Duration.ofSeconds(amount);
                    default:
                        throw new UnsupportedOperationException("\"" + str + "\" can't parse to Duration");
                }
            } catch (ArithmeticException e) {
                throw new UnsupportedOperationException("\"" + str + "\" can't parse to Duration", e);
            }
        }

        try {
            if (ISO8601.matcher(value).matches()) {
                return Duration.parse(value);
            }
        } catch (DateTimeParseException e) {
            throw new UnsupportedOperationException("\"" + str + "\" can't parse to Duration", e);
        }

        try {
            long millis = Long.parseLong(value);
            return Duration.ofMillis(millis);
        } catch (Exception e) {
            throw new UnsupportedOperationException("\"" + str + "\" can't parse to Duration", e);
        }
    }
}
