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
package org.apache.seata.rm.datasource.undo.parser;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Class names used in the on-disk AT before/after image formats. */
final class UndoLogValueTypes {
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList(
            "java.lang.Object",
            "java.lang.String",
            "java.lang.Number",
            "java.lang.Boolean",
            "java.lang.Byte",
            "java.lang.Character",
            "java.lang.Short",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Float",
            "java.lang.Double",
            "java.math.BigDecimal",
            "java.math.BigInteger",
            "java.util.Date",
            "java.util.UUID",
            "java.sql.Date",
            "java.sql.Time",
            "java.sql.Timestamp",
            "java.time.LocalDateTime",
            "java.time.LocalDate",
            "java.time.LocalTime",
            "java.time.Instant",
            "java.time.OffsetDateTime",
            "java.time.OffsetTime",
            "java.time.ZonedDateTime",
            "java.time.ZoneOffset",
            "java.util.ArrayList",
            "java.util.LinkedList",
            "java.util.Arrays$ArrayList",
            "java.util.Collections$EmptyList",
            "java.util.Collections$SingletonList",
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.HashSet",
            "java.util.LinkedHashSet",
            "java.util.TreeMap",
            "java.util.TreeSet",
            "java.util.concurrent.ConcurrentHashMap",
            "java.util.Collections$UnmodifiableRandomAccessList",
            "java.util.ImmutableCollections$List12",
            "java.util.ImmutableCollections$ListN",
            "javax.sql.rowset.serial.SerialBlob",
            "javax.sql.rowset.serial.SerialClob",
            "javax.sql.rowset.serial.SerialRef",
            "javax.sql.rowset.serial.SerialDatalink",
            "javax.sql.rowset.serial.SerialJavaObject",
            "java.net.URL",
            "dm.jdbc.driver.DmdbTimestamp"));

    static {
        for (String name : Arrays.asList(
                "rm.datasource.undo.BranchUndoLog",
                "rm.datasource.undo.SQLUndoLog",
                "rm.datasource.sql.struct.TableRecords",
                "rm.datasource.sql.struct.TableRecords$EmptyTableRecords",
                "rm.datasource.sql.struct.Row",
                "rm.datasource.sql.struct.Field",
                "rm.datasource.sql.struct.KeyType",
                "rm.datasource.sql.serial.SerialArray",
                "sqlparser.SQLType",
                "sqlparser.struct.TableMeta",
                "sqlparser.struct.SqlServerTableMeta",
                "sqlparser.struct.ColumnMeta",
                "sqlparser.struct.IndexMeta",
                "sqlparser.struct.IndexType")) {
            TYPES.add("org.apache.seata." + name);
            TYPES.add("io.seata." + name);
        }
        for (String name :
                System.getProperty("seata.undo.additionalAllowedTypes", "").split(",")) {
            if (!name.trim().isEmpty()) {
                TYPES.add(name.trim());
            }
        }
    }

    private UndoLogValueTypes() {}

    static boolean allows(String name) {
        return allows(name, Collections.emptySet());
    }

    static boolean allows(String name, Set<String> extensions) {
        int i = 0;
        while (i < name.length() && name.charAt(i) == '[') {
            i++;
        }
        if (i > 0) {
            if (i == name.length() - 1) {
                return "ZBCSIJFD".indexOf(name.charAt(i)) >= 0;
            }
            if (i == name.length() || name.charAt(i) != 'L' || !name.endsWith(";")) {
                return false;
            }
            name = name.substring(i + 1, name.length() - 1);
        }
        return TYPES.contains(name) || extensions.contains(name);
    }

    static void requireAllowed(String name) {
        if (!allows(name)) {
            throw new IllegalArgumentException("Unconfigured undo log value type: " + name);
        }
    }
}
