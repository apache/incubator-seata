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
package org.apache.seata.rm.datasource.undo.mysql;

import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.SqlGenerateUtils;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.KeyType;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.AbstractUndoExecutor;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.util.ColumnUtils;
import org.apache.seata.sqlparser.util.JdbcConstants;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The type My sql undo update executor.
 *
 */
public class MySQLUndoUpdateExecutor extends AbstractUndoExecutor {

    /**
     * UPDATE a SET x = ?, y = ?, z = ? WHERE pk1 = ? and pk2 = ?
     */
    private static final String UPDATE_SQL_TEMPLATE = "UPDATE %s SET %s WHERE %s ";

    @Override
    public void executeOn(ConnectionProxy connectionProxy) throws SQLException {
        if (sqlUndoLog.getSqlType() == SQLType.UPDATE) {
            normalizeQuotedFields(sqlUndoLog.getBeforeImage(), sqlUndoLog.getAfterImage());
            normalizeQuotedFields(sqlUndoLog.getAfterImage(), null);
        }
        super.executeOn(connectionProxy);
    }

    // PK binding and dirty-data validation compare physical names before SQL is rendered.
    // Rows in an image share one projection. Only visit other rows for a legacy quoted field.
    private void normalizeQuotedFields(TableRecords image, TableRecords afterImage) throws SQLException {
        if (image == null || CollectionUtils.isEmpty(image.getRows())) {
            return;
        }
        TableMeta meta = image.getTableMeta();
        if (meta == null || meta.getAllColumns().isEmpty()) {
            return;
        }
        List<Field> fields = image.getRows().get(0).getFields();
        boolean legacyProjection = false;
        for (int i = 0; i < fields.size(); i++) {
            String name = fields.get(i).getName();
            if (!name.startsWith("`")) {
                continue;
            }
            String paired = pairedColumnName(afterImage, fields, i);
            String resolved = paired != null ? paired : ColumnUtils.resolveUndoColumnName(name, meta);
            if (!name.equals(resolved)) {
                // A missing literal column can look like a quoted name after a schema change.
                if (paired != null && !meta.getAllColumns().containsKey(paired)) {
                    throw new SQLException(
                            "Missing MySQL UPDATE undo column " + paired + " in " + image.getTableName());
                }
                if (paired == null && !legacyProjection) {
                    if (!hasQuotedProjection(fields, meta)) {
                        throw new SQLException(
                                "Ambiguous MySQL UPDATE undo column " + name + " in " + image.getTableName());
                    }
                    legacyProjection = true;
                }
                String physical = meta.getColumnMeta(resolved).getColumnName();
                for (Row row : image.getRows()) {
                    Field field = row.getFields().get(i);
                    if (name.equals(field.getName())) {
                        field.setName(physical);
                    }
                }
            }
        }
    }

    // Only a matching physical name at the same projection position disambiguates
    // a quoted before field from a JDBC name containing literal backticks.
    private static String pairedColumnName(TableRecords afterImage, List<Field> before, int index) {
        if (afterImage == null || CollectionUtils.isEmpty(afterImage.getRows())) {
            return null;
        }
        List<Field> after = afterImage.getRows().get(0).getFields();
        if (after.size() != before.size()) {
            return null;
        }
        Field field = after.get(index);
        Field original = before.get(index);
        if (original.getKeyType() != field.getKeyType() || original.getType() != field.getType()) {
            return null;
        }
        String physical = field.getName();
        return original.getName().equals(ColumnUtils.escapePhysicalColumnName(physical, JdbcConstants.MYSQL))
                ? physical
                : null;
    }

    private static boolean hasQuotedProjection(List<Field> fields, TableMeta meta) {
        Set<String> keys = new HashSet<>(meta.getPrimaryKeyOnlyName());
        if (keys.isEmpty()) {
            return false;
        }
        Set<String> physicalNames = new HashSet<>();
        boolean quotedValue = false;
        for (Field field : fields) {
            String name = field.getName();
            String resolved = ColumnUtils.resolveUndoColumnName(name, meta);
            ColumnMeta column = meta.getColumnMeta(resolved);
            if (column == null || !physicalNames.add(column.getColumnName())) {
                return false;
            }
            if (field.getKeyType() == KeyType.PRIMARY_KEY) {
                if (name.equals(resolved) || !keys.remove(column.getColumnName())) {
                    return false;
                }
            } else if (!name.equals(resolved)) {
                quotedValue = true;
            }
        }
        // A lone missing quoted PK can itself be a renamed physical column.
        return quotedValue && keys.isEmpty();
    }

    /**
     * Undo Update.
     *
     * @return sql
     */
    @Override
    protected String buildUndoSQL() {
        TableRecords beforeImage = sqlUndoLog.getBeforeImage();
        List<Row> beforeImageRows = beforeImage.getRows();
        if (CollectionUtils.isEmpty(beforeImageRows)) {
            throw new ShouldNeverHappenException("Invalid UNDO LOG"); // TODO
        }
        Row row = beforeImageRows.get(0);

        List<Field> nonPkFields = row.nonPrimaryKeys();
        // update sql undo log before image all field come from table meta. need add escape.
        // see BaseTransactionalExecutor#buildTableRecords
        String updateColumns = nonPkFields.stream()
                .map(field -> {
                    String addEscape = ColumnUtils.escapeUndoColumnName(
                            field.getName(), JdbcConstants.MYSQL, beforeImage.getTableMeta());
                    return addEscape + " = " + MySQLJsonHelper.convertIfJson(field, beforeImage.getTableMeta());
                })
                .collect(Collectors.joining(", "));

        List<String> pkNameList = getOrderedPkList(beforeImage, row, JdbcConstants.MYSQL).stream()
                .map(e ->
                        ColumnUtils.escapeUndoColumnName(e.getName(), JdbcConstants.MYSQL, beforeImage.getTableMeta()))
                .collect(Collectors.toList());
        String whereSql = SqlGenerateUtils.buildWhereConditionByPKs(pkNameList, JdbcConstants.MYSQL);

        return String.format(UPDATE_SQL_TEMPLATE, sqlUndoLog.getTableName(), updateColumns, whereSql);
    }

    /**
     * Instantiates a new My sql undo update executor.
     *
     * @param sqlUndoLog the sql undo log
     */
    public MySQLUndoUpdateExecutor(SQLUndoLog sqlUndoLog) {
        super(sqlUndoLog);
    }

    @Override
    protected TableRecords getUndoRows() {
        return sqlUndoLog.getBeforeImage();
    }
}
