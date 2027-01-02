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
import org.apache.seata.rm.datasource.DataCompareUtils;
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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    private static final boolean[] OPERATORS = new boolean[128];

    static {
        for (char operator : "+-*/%&|^~<>=!(".toCharArray()) {
            OPERATORS[operator] = true;
        }
    }

    @Override
    public void executeOn(ConnectionProxy connectionProxy) throws SQLException {
        if (sqlUndoLog.getSqlType() == SQLType.UPDATE) {
            TableRecords before = sqlUndoLog.getBeforeImage();
            TableRecords after = sqlUndoLog.getAfterImage();
            normalizeQuotedFields(before, after);
            normalizeQuotedFields(after, null);
            if (!IS_UNDO_DATA_VALIDATION_ENABLE) {
                checkNumericLiterals(connectionProxy, before, after);
            }
        }
        super.executeOn(connectionProxy);
    }

    @Override
    protected void validateUnchangedImage(ConnectionProxy connection) throws SQLException {
        if (sqlUndoLog.getSqlType() == SQLType.UPDATE) {
            checkNumericLiterals(connection, sqlUndoLog.getBeforeImage(), sqlUndoLog.getAfterImage());
        }
    }

    // Older RMs could select 1E3 or a+b without quoting the physical column. Only
    // supplement validation when the usual path skips the locking SELECT.
    private void checkNumericLiterals(ConnectionProxy connection, TableRecords before, TableRecords after)
            throws SQLException {
        if (before == null
                || CollectionUtils.isEmpty(before.getRows())
                || after == null
                || CollectionUtils.isEmpty(after.getRows())) {
            return;
        }
        TableRecords current = null;
        List<Field> fields = before.getRows().get(0).getFields();
        for (int i = 0; i < fields.size(); i++) {
            Field field = fields.get(i);
            String name = field.getName();
            if (name.isEmpty() || field.getKeyType() == KeyType.PRIMARY_KEY) {
                continue;
            }
            boolean operator = hasOperator(name);
            boolean ambiguous = (operator && referencesColumns(name))
                    || (isNumericLiteral(name, field.getValue(), operator)
                            && matchesNumericProjection(before, after, field, i));
            if (!ambiguous) {
                continue;
            }
            if (current == null) {
                current = queryCurrentRecords(connection);
            }
            // For arithmetic expressions also verify the JDBC representation for each key.
            boolean matches = operator ? matchesColumn(after, current, name) : hasOnlyLiteralValues(current, field, i);
            if (current.size() != before.size() || !matches) {
                throw new SQLException(
                        "Ambiguous MySQL UPDATE undo value for " + name + " in " + before.getTableName());
            }
        }
    }

    // An old projection such as a+b or ABS(a) can have a different value for each key.
    // Never evaluate text from the log as SQL. Compare the quoted column by primary key.
    private static boolean matchesColumn(TableRecords after, TableRecords current, String name) {
        List<String> keys = after.getTableMeta().getPrimaryKeyOnlyName();
        Map<String, Map<String, Field>> expected = DataCompareUtils.rowListToMap(after.getRows(), keys);
        Map<String, Map<String, Field>> actual = DataCompareUtils.rowListToMap(current.getRows(), keys);
        if (expected.size() != after.size() || actual.size() != expected.size()) {
            return false;
        }
        String column = name.toUpperCase();
        for (Map.Entry<String, Map<String, Field>> entry : expected.entrySet()) {
            Map<String, Field> row = actual.get(entry.getKey());
            Field recorded = entry.getValue().get(column);
            if (row == null
                    || recorded == null
                    || !DataCompareUtils.isFieldEquals(recorded, row.get(column))
                            .getResult()) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasOperator(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < OPERATORS.length && OPERATORS[c]) {
                return true;
            }
        }
        return false;
    }

    private static boolean referencesColumns(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            // The exponent in 1e1+1 is part of a constant. In 1e1+a the a is a column.
            if ((c == 'e' || c == 'E') && i > 0 && Character.isDigit(name.charAt(i - 1))) {
                continue;
            }
            if (c == '_' || c == '$' || Character.isLetter(c) || c > 127) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExponent(String name) {
        return name.charAt(0) <= '9' && (name.indexOf('e') >= 0 || name.indexOf('E') >= 0);
    }

    private static boolean isNumericLiteral(String name, Object value, boolean operator) {
        if (value instanceof byte[]) {
            return name.startsWith("0x")
                    || name.startsWith("0b")
                    || name.startsWith("X'")
                    || name.startsWith("x'")
                    || name.startsWith("B'")
                    || name.startsWith("b'");
        }
        if (!(value instanceof Number) || (!operator && name.charAt(0) > '9')) {
            return false;
        }
        try {
            // MySQL evaluates exponents as DOUBLE, including underflow and rounding.
            if (value instanceof Double && isExponent(name)) {
                return Double.parseDouble(name) == (Double) value;
            }
            return new BigDecimal(name).compareTo(new BigDecimal(value.toString())) == 0;
        } catch (NumberFormatException ignored) {
            // A constant expression such as 1+2 also has the expression as its JDBC label.
            return operator;
        }
    }

    private static boolean matchesNumericProjection(TableRecords before, TableRecords after, Field field, int index) {
        // Batch projections can be in different orders across images.
        String name = field.getName();
        List<Field> fields = after.getRows().get(0).getFields();
        int afterIndex = index;
        if (index >= fields.size() || !name.equals(fields.get(index).getName())) {
            afterIndex = 0;
            while (afterIndex < fields.size()
                    && !name.equals(fields.get(afterIndex).getName())) {
                afterIndex++;
            }
            if (afterIndex == fields.size()) {
                return false;
            }
        }
        return hasOnlyLiteralValues(before, field, index)
                && hasOnlyLiteralValues(after, field, afterIndex)
                && !isLiteralAfterPhysicalColumn(field, fields.get(afterIndex));
    }

    // Some legacy batches selected `1E3` before the update but 1E3 afterwards.
    // Connector/J returns a Double for the exponent and a Long for a small integer
    // literal. Require a distinct, column-compatible before value. In particular,
    // a DOUBLE 1000 in both images is indistinguishable from two literal projections.
    private static boolean isLiteralAfterPhysicalColumn(Field before, Field after) {
        Object value = before.getValue();
        Object expression = after.getValue();
        if (before.getType() != after.getType()
                || before.getKeyType() != after.getKeyType()
                || expression == null
                || value.getClass() == expression.getClass()) {
            return false;
        }
        String name = before.getName();
        boolean exponent = name.indexOf('e') >= 0 || name.indexOf('E') >= 0;
        Class<?> literalType = exponent ? Double.class : Long.class;
        if (expression.getClass() != literalType) {
            return false;
        }
        switch (before.getType()) {
            case Types.TINYINT:
            case Types.SMALLINT:
                return value instanceof Integer;
            case Types.INTEGER:
                return value instanceof Integer || value instanceof Long;
            case Types.BIGINT:
                return value instanceof Long || value instanceof BigInteger;
            case Types.REAL:
            case Types.FLOAT:
                return value instanceof Float;
            case Types.DOUBLE:
                return value instanceof Double;
            case Types.DECIMAL:
            case Types.NUMERIC:
                return value instanceof BigDecimal;
            default:
                return false;
        }
    }

    private static boolean hasOnlyLiteralValues(TableRecords image, Field reference, int index) {
        Object expected = reference.getValue();
        for (Row row : image.getRows()) {
            Object value = row.getFields().get(index).getValue();
            if (!Objects.deepEquals(expected, value)) {
                // Compare to the actual logged value, not the possibly rounded column name.
                if (!(expected instanceof Number)
                        || !(value instanceof Number)
                        || new BigDecimal(expected.toString()).compareTo(new BigDecimal(value.toString())) != 0) {
                    return false;
                }
                expected = value;
            }
        }
        return true;
    }

    // PK binding and dirty-data validation compare physical names before SQL is rendered.
    // Rows in an image share one projection. Only visit other rows for a paired before field.
    private void normalizeQuotedFields(TableRecords image, TableRecords afterImage) throws SQLException {
        if (image == null || CollectionUtils.isEmpty(image.getRows())) {
            return;
        }
        List<Field> fields = image.getRows().get(0).getFields();
        for (int i = 0; i < fields.size(); i++) {
            String name = fields.get(i).getName();
            if (!name.isEmpty() && name.charAt(0) == '`') {
                TableMeta meta = image.getTableMeta();
                if (meta != null && !meta.getAllColumns().isEmpty()) {
                    normalizeProjection(image, fields, matchingAfterFields(afterImage, fields), i);
                }
                return;
            }
        }
    }

    private static void normalizeProjection(TableRecords image, List<Field> fields, List<Field> pairedFields, int first)
            throws SQLException {
        for (int i = first; i < fields.size(); i++) {
            String name = fields.get(i).getName();
            if (!name.startsWith("`")) {
                continue;
            }
            if (pairedFields.isEmpty() || name.equals(pairedFields.get(i).getName())) {
                // Even a fully quoted projection can consist of literal JDBC names.
                // Never strip backticks just because the unquoted names exist after a schema change.
                if (!image.getTableMeta().getAllColumns().containsKey(name)) {
                    throw new SQLException(
                            "Ambiguous MySQL UPDATE undo column " + name + " in " + image.getTableName());
                }
                continue;
            }
            restorePhysicalName(image, i, name, pairedFields.get(i).getName());
        }
    }

    private static void restorePhysicalName(TableRecords image, int index, String name, String paired)
            throws SQLException {
        ColumnMeta column = image.getTableMeta().getColumnMeta(paired);
        if (column == null) {
            throw new SQLException("Missing MySQL UPDATE undo column " + paired + " in " + image.getTableName());
        }
        for (Row row : image.getRows()) {
            Field field = row.getFields().get(index);
            if (name.equals(field.getName())) {
                field.setName(column.getColumnName());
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
            if (!name.equals(physical) && !isQuotedName(name, physical)) {
                return Collections.emptyList();
            }
        }
        return after;
    }

    private static boolean isQuotedName(String name, String physical) {
        if (physical.indexOf('`') >= 0) {
            return name.equals(ColumnUtils.escapePhysicalColumnName(physical, JdbcConstants.MYSQL));
        }
        return name.length() == physical.length() + 2
                && name.charAt(0) == '`'
                && name.charAt(name.length() - 1) == '`'
                && name.startsWith(physical, 1);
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
