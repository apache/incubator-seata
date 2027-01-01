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
import java.util.Collections;
import java.util.List;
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
    // Rows in an image share one projection. Only visit other rows for a paired before field.
    private void normalizeQuotedFields(TableRecords image, TableRecords afterImage) throws SQLException {
        if (image == null || CollectionUtils.isEmpty(image.getRows())) {
            return;
        }
        TableMeta meta = image.getTableMeta();
        if (meta == null || meta.getAllColumns().isEmpty()) {
            return;
        }
        List<Field> fields = image.getRows().get(0).getFields();
        List<Field> pairedFields = null;
        for (int i = 0; i < fields.size(); i++) {
            String name = fields.get(i).getName();
            if (!name.startsWith("`")) {
                continue;
            }
            if (pairedFields == null) {
                pairedFields = matchingAfterFields(afterImage, fields);
            }
            if (pairedFields.isEmpty() || name.equals(pairedFields.get(i).getName())) {
                // Even a fully quoted projection can consist of literal JDBC names.
                // Never strip backticks just because the unquoted names exist after a schema change.
                if (!meta.getAllColumns().containsKey(name)) {
                    throw new SQLException(
                            "Ambiguous MySQL UPDATE undo column " + name + " in " + image.getTableName());
                }
                continue;
            }
            String paired = pairedFields.get(i).getName();
            ColumnMeta column = meta.getColumnMeta(paired);
            if (column == null) {
                throw new SQLException("Missing MySQL UPDATE undo column " + paired + " in " + image.getTableName());
            }
            for (Row row : image.getRows()) {
                Field field = row.getFields().get(i);
                if (name.equals(field.getName())) {
                    field.setName(column.getColumnName());
                }
            }
        }
    }

    // Legacy batch UPDATEs can reorder columns between images. A literal `a` can
    // then line up with a different column a of the same type. Check the entire
    // projection before interpreting any before-image name as SQL quoting.
    private static List<Field> matchingAfterFields(TableRecords afterImage, List<Field> before) {
        if (afterImage == null || CollectionUtils.isEmpty(afterImage.getRows())) {
            return Collections.emptyList();
        }
        List<Field> after = afterImage.getRows().get(0).getFields();
        if (after.size() != before.size()) {
            return Collections.emptyList();
        }
        for (int i = 0; i < before.size(); i++) {
            Field original = before.get(i);
            Field field = after.get(i);
            if (original.getKeyType() != field.getKeyType() || original.getType() != field.getType()) {
                return Collections.emptyList();
            }
            String name = original.getName();
            String physical = field.getName();
            if (!name.equals(physical)
                    && !name.equals(ColumnUtils.escapePhysicalColumnName(physical, JdbcConstants.MYSQL))) {
                return Collections.emptyList();
            }
        }
        return after;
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
