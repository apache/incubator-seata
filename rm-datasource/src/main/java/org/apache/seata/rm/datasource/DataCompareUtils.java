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
package org.apache.seata.rm.datasource;

import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.core.model.Result;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.AbstractUndoLogManager;
import org.apache.seata.rm.datasource.undo.parser.FastjsonUndoLogParser;
import org.apache.seata.rm.datasource.undo.parser.JacksonUndoLogParser;
import org.apache.seata.sqlparser.struct.TableMeta;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The type Data compare utils.
 *
 */
public class DataCompareUtils {

    private DataCompareUtils() {}

    /**
     * Is field equals result.
     *
     * @param f0 the f 0
     * @param f1 the f 1
     * @return the result
     */
    public static Result<Boolean> isFieldEquals(Field f0, Field f1) {
        if (f0 == null) {
            return Result.build(f1 == null);
        } else {
            if (f1 == null) {
                return Result.build(false);
            } else {
                if (StringUtils.equalsIgnoreCase(f0.getName(), f1.getName()) && f0.getType() == f1.getType()) {
                    if (f0.getValue() == null) {
                        return Result.build(f1.getValue() == null);
                    } else {
                        if (f1.getValue() == null) {
                            return Result.buildWithParams(
                                    false, "Field not equals, name {}, new value is null", f0.getName());
                        } else {
                            String currentSerializer = AbstractUndoLogManager.getCurrentSerializer();
                            if (StringUtils.equals(currentSerializer, FastjsonUndoLogParser.NAME)) {
                                convertType(f0, f1);
                            }
                            if (StringUtils.equals(currentSerializer, JacksonUndoLogParser.NAME)) {
                                Object v0 = f0.getValue();
                                Object v1 = f1.getValue();
                                if (isDmdbTimestamp(v0) && isDmdbTimestamp(v1)) {
                                    Instant i0 = toInstant(v0);
                                    Instant i1 = toInstant(v1);
                                    boolean equals = Objects.equals(i0, i1);
                                    return equals
                                            ? Result.ok()
                                            : Result.buildWithParams(
                                                    false,
                                                    "Field not equals (DmdbTimestamp), name {}, old value {}, new value {}",
                                                    f0.getName(),
                                                    v0,
                                                    v1);
                                }
                            }
                            boolean result = Objects.deepEquals(f0.getValue(), f1.getValue());
                            if (result) {
                                return Result.ok();
                            } else {
                                return Result.buildWithParams(
                                        false,
                                        "Field not equals, name {}, old value {}, new value {}",
                                        f0.getName(),
                                        f0.getValue(),
                                        f1.getValue());
                            }
                        }
                    }
                } else {
                    return Result.buildWithParams(
                            false,
                            "Field not equals, old name {} type {}, new name {} type {}",
                            f0.getName(),
                            f0.getType(),
                            f1.getName(),
                            f1.getType());
                }
            }
        }
    }

    /**
     * fastjson writes a Timestamp as "yyyy-MM-dd HH:mm:ss[.f]" and a LocalDateTime (what MySQL Connector/J 8 returns
     * for DATETIME) as ISO "yyyy-MM-ddTHH:mm[:ss[.f]]". Accept either form. Match the type of the value it is compared
     * with when that is a Timestamp or a LocalDateTime, otherwise keep the type the string was written from, so the
     * converted value still matches the database value in the later comparisons of the same undo validation.
     */
    private static Object parseDateTime(String text, Object other) {
        boolean iso = text.indexOf('T') > 0;
        LocalDateTime dateTime = toLocalDateTime(text);
        if (other instanceof LocalDateTime || (iso && !(other instanceof Timestamp))) {
            return dateTime;
        }
        return Timestamp.valueOf(dateTime);
    }

    /**
     * An earlier comparison of the same undo validation may already have turned the string into a Timestamp, for an
     * undo log written while the driver still returned Timestamp. Compare it as a LocalDateTime when the other value
     * is one.
     */
    private static void alignDateTime(Field field, Field other) {
        if (field.getValue() instanceof Timestamp && other.getValue() instanceof LocalDateTime) {
            field.setValue(((Timestamp) field.getValue()).toLocalDateTime());
        }
    }

    private static LocalDateTime toLocalDateTime(String text) {
        return text.indexOf('T') > 0
                ? LocalDateTime.parse(text)
                : Timestamp.valueOf(text).toLocalDateTime();
    }

    private static void convertType(Field f0, Field f1) {
        int f0Type = f0.getType();
        int f1Type = f1.getType();
        if (f0Type == Types.DATE && f0.getValue().getClass().equals(String.class)) {
            String[] strings = f0.getValue().toString().split(" ");
            f0.setValue(Date.valueOf(strings[0]));
        }
        if (f1Type == Types.DATE && f1.getValue().getClass().equals(String.class)) {
            String[] strings = f1.getValue().toString().split(" ");
            f1.setValue(Date.valueOf(strings[0]));
        }
        if (f0Type == Types.TIME && f0.getValue().getClass().equals(String.class)) {
            f0.setValue(Time.valueOf(f0.getValue().toString()));
        }
        if (f1Type == Types.TIME && f1.getValue().getClass().equals(String.class)) {
            f1.setValue(Time.valueOf(f1.getValue().toString()));
        }
        if (f0Type == Types.TIMESTAMP && f0.getValue().getClass().equals(String.class)) {
            f0.setValue(parseDateTime(f0.getValue().toString(), f1.getValue()));
        }
        if (f1Type == Types.TIMESTAMP && f1.getValue().getClass().equals(String.class)) {
            f1.setValue(parseDateTime(f1.getValue().toString(), f0.getValue()));
        }
        if (f0Type == Types.TIMESTAMP) {
            alignDateTime(f0, f1);
            alignDateTime(f1, f0);
        }
        if (f0Type == Types.DECIMAL && f0.getValue().getClass().equals(Integer.class)) {
            f0.setValue(new BigDecimal(f0.getValue().toString()));
        }
        if (f1Type == Types.DECIMAL && f1.getValue().getClass().equals(Integer.class)) {
            f1.setValue(new BigDecimal(f1.getValue().toString()));
        }
        if (f0Type == Types.BIGINT && f0.getValue().getClass().equals(Integer.class)) {
            f0.setValue(Long.parseLong(f0.getValue().toString()));
        }
        if (f1Type == Types.BIGINT && f1.getValue().getClass().equals(Integer.class)) {
            f1.setValue(Long.parseLong(f1.getValue().toString()));
        }
    }

    /**
     * Is records equals result.
     *
     * @param beforeImage the before image
     * @param afterImage  the after image
     * @return the result
     */
    public static Result<Boolean> isRecordsEquals(TableRecords beforeImage, TableRecords afterImage) {
        if (beforeImage == null) {
            return Result.build(afterImage == null, null);
        } else {
            if (afterImage == null) {
                return Result.build(false, null);
            }
            if (beforeImage.getTableName().equalsIgnoreCase(afterImage.getTableName())
                    && CollectionUtils.isSizeEquals(beforeImage.getRows(), afterImage.getRows())) {
                // when image is EmptyTableRecords, getTableMeta will throw an exception
                if (CollectionUtils.isEmpty(beforeImage.getRows())) {
                    return Result.ok();
                }
                return compareRows(beforeImage.getTableMeta(), beforeImage.getRows(), afterImage.getRows());
            } else {
                return Result.build(false, null);
            }
        }
    }

    /**
     * Is rows equals result.
     *
     * @param tableMetaData the table meta data
     * @param oldRows       the old rows
     * @param newRows       the new rows
     * @return the result
     */
    public static Result<Boolean> isRowsEquals(TableMeta tableMetaData, List<Row> oldRows, List<Row> newRows) {
        if (!CollectionUtils.isSizeEquals(oldRows, newRows)) {
            return Result.build(false, null);
        }
        return compareRows(tableMetaData, oldRows, newRows);
    }

    private static Result<Boolean> compareRows(TableMeta tableMetaData, List<Row> oldRows, List<Row> newRows) {
        // old row to map
        Map<String, Map<String, Field>> oldRowsMap = rowListToMap(oldRows, tableMetaData.getPrimaryKeyOnlyName());
        // new row to map
        Map<String, Map<String, Field>> newRowsMap = rowListToMap(newRows, tableMetaData.getPrimaryKeyOnlyName());
        // compare data
        for (Map.Entry<String, Map<String, Field>> oldEntry : oldRowsMap.entrySet()) {
            String key = oldEntry.getKey();
            Map<String, Field> oldRow = oldEntry.getValue();
            Map<String, Field> newRow = newRowsMap.get(key);
            if (newRow == null) {
                return Result.buildWithParams(false, "compare row failed, rowKey {}, reason [newRow is null]", key);
            }
            for (Map.Entry<String, Field> oldRowEntry : oldRow.entrySet()) {
                String fieldName = oldRowEntry.getKey();
                Field oldField = oldRowEntry.getValue();
                Field newField = newRow.get(fieldName);
                if (newField == null) {
                    return Result.buildWithParams(
                            false,
                            "compare row failed, rowKey {}, fieldName {}, reason [newField is null]",
                            key,
                            fieldName);
                }
                Result<Boolean> oldEqualsNewFieldResult = isFieldEquals(oldField, newField);
                if (!oldEqualsNewFieldResult.getResult()) {
                    return oldEqualsNewFieldResult;
                }
            }
        }
        return Result.ok();
    }

    /**
     * Row list to map map.
     *
     * @param rowList        the row list
     * @param primaryKeyList the primary key list
     * @return the map
     */
    public static Map<String, Map<String, Field>> rowListToMap(List<Row> rowList, List<String> primaryKeyList) {
        // {value of primaryKey, value of all columns}
        Map<String, Map<String, Field>> rowMap = new HashMap<>();
        for (Row row : rowList) {
            // ensure the order of column
            List<Field> rowFieldList = row.getFields().stream()
                    .sorted(Comparator.comparing(Field::getName))
                    .collect(Collectors.toList());
            // {uppercase fieldName : field}
            Map<String, Field> colsMap = new HashMap<>();
            StringBuilder rowKey = new StringBuilder();
            boolean firstUnderline = false;
            for (int j = 0; j < rowFieldList.size(); j++) {
                Field field = rowFieldList.get(j);
                if (primaryKeyList.stream().anyMatch(e -> field.getName().equals(e))) {
                    if (firstUnderline && j > 0) {
                        rowKey.append("_");
                    }
                    rowKey.append(escapeRowKeyValue(rowKeyValue(field)));
                    firstUnderline = true;
                }
                colsMap.put(field.getName().trim().toUpperCase(), field);
            }
            rowMap.put(rowKey.toString(), colsMap);
        }
        return rowMap;
    }

    /**
     * Rows are matched by the text of their primary key values before any field is converted. With fastjson a date
     * time value has several texts: the undo log holds "yyyy-MM-dd HH:mm:ss[.f]" or the ISO form, while the row read
     * from the database holds a Timestamp (whose text always ends with a fraction) or a LocalDateTime. Use one text
     * for all of them, so a date time primary key still finds its row.
     */
    private static String rowKeyValue(Field field) {
        Object value = field.getValue();
        if (field.getType() == Types.TIMESTAMP
                && StringUtils.equals(AbstractUndoLogManager.getCurrentSerializer(), FastjsonUndoLogParser.NAME)) {
            if (value instanceof LocalDateTime) {
                return value.toString();
            }
            if (value instanceof Timestamp) {
                return ((Timestamp) value).toLocalDateTime().toString();
            }
            if (value instanceof String) {
                try {
                    return toLocalDateTime((String) value).toString();
                } catch (IllegalArgumentException | DateTimeException e) {
                    // not a date time text, keep it as it is
                }
            }
        }
        return String.valueOf(value);
    }

    /**
     * The values of a composite primary key are joined with "_". Escape that separator in each value, so keys such as
     * ("a_b", "c") and ("a", "b_c") do not build the same row key and one row does not hide the other.
     */
    private static String escapeRowKeyValue(String value) {
        return value.replace("\\", "\\\\").replace("_", "\\_");
    }

    private static boolean isDmdbTimestamp(Object obj) {
        return obj != null
                && "dm.jdbc.driver.DmdbTimestamp".equals(obj.getClass().getName());
    }

    private static Instant toInstant(Object dmdbTimestamp) {
        try {
            Method toInstantMethod = dmdbTimestamp.getClass().getMethod("toInstant");
            return (Instant) toInstantMethod.invoke(dmdbTimestamp);
        } catch (Exception e) {
            throw new RuntimeException("Failed to convert DmdbTimestamp to Instant", e);
        }
    }
}
