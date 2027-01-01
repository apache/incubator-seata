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
package org.apache.seata.rm.datasource.exec;

import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.DefaultValues;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.common.util.IOUtil;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.config.ConfigurationFactory;
import org.apache.seata.rm.datasource.ConnectionContext;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.SqlGenerateUtils;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.UndoLogConstants;
import org.apache.seata.rm.datasource.undo.parser.FastjsonUndoLogParser;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLUpdateRecognizer;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.util.ColumnUtils;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/**
 * The type Update executor.
 *
 * @param <T> the type parameter
 * @param <S> the type parameter
 */
public class UpdateExecutor<T, S extends Statement> extends AbstractDMLBaseExecutor<T, S> {

    private static final boolean MYSQL_LEGACY_COMPATIBILITY = ConfigurationFactory.getInstance()
            .getBoolean(
                    ConfigurationKeys.TRANSACTION_UNDO_MYSQL_LEGACY_COMPATIBILITY,
                    DefaultValues.DEFAULT_MYSQL_LEGACY_COMPATIBILITY);

    private static final Pattern NUMERIC_LITERAL =
            Pattern.compile("[0-9]+(?:[eE][0-9]+)?|0[xX][0-9a-fA-F]+|0[bB][01]+");

    /**
     * Instantiates a new Update executor.
     *
     * @param statementProxy    the statement proxy
     * @param statementCallback the statement callback
     * @param sqlRecognizer     the sql recognizer
     */
    public UpdateExecutor(
            StatementProxy<S> statementProxy, StatementCallback<T, S> statementCallback, SQLRecognizer sqlRecognizer) {
        super(statementProxy, statementCallback, sqlRecognizer);
    }

    @Override
    protected TableRecords beforeImage() throws SQLException {
        ArrayList<List<Object>> paramAppenderList = new ArrayList<>();
        TableMeta tmeta = getTableMeta();
        String selectSQL = buildBeforeImageSQL(tmeta, paramAppenderList);
        TableRecords records = buildTableRecords(tmeta, selectSQL, paramAppenderList);
        checkRollbackCompatibility(records, statementProxy.getConnectionProxy(), false);
        return records;
    }

    static boolean requiresLegacyRollback(String dbType) {
        return MYSQL_LEGACY_COMPATIBILITY && ColumnUtils.isMySQLFamily(dbType);
    }

    // The TC can deliver rollback to a different RM. Check the actual JDBC projection once,
    // including PKs and automatic columns, while we can still abort before executing the DML.
    static void checkRollbackCompatibility(TableRecords records, ConnectionProxy connection, boolean multi) {
        if (records == null || records.size() == 0 || !requiresLegacyRollback(connection.getDbType())) {
            return;
        }
        // Use the same transaction state as ConnectionProxy.doCommit. A global lock alone writes no undo log.
        ConnectionContext context = connection.getContext();
        if (context != null && context.inGlobalTransaction()) {
            checkLegacyColumns(records, multi ? UndoLogConstants.DEFAULT_SERIALIZER : null);
        }
    }

    static void checkLegacyColumns(TableRecords records, String multiUpdateSerializer) {
        boolean checkDateTime = FastjsonUndoLogParser.NAME.equalsIgnoreCase(multiUpdateSerializer);
        for (Field field : records.getRows().get(0).getFields()) {
            String name = field.getName();
            if (needsLegacyQuoting(name) || (checkDateTime && isAutomaticDateTime(field, records.getTableMeta()))) {
                throw new NotSupportYetException("Older RMs cannot safely roll back MySQL UPDATE column " + name
                        + ". Disable " + ConfigurationKeys.TRANSACTION_UNDO_MYSQL_LEGACY_COMPATIBILITY
                        + " only after upgrading all RMs sharing this resource.");
            }
        }
    }

    // The 2.6/2.7 readers only quote known keywords. A dot becomes a qualifier, and a
    // numeric PK such as 1E3 can turn the WHERE condition into a constant comparison.
    private static boolean needsLegacyQuoting(String name) {
        if (name.isEmpty()) {
            return true;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 128 && c != '_' && c != '$' && !Character.isLetterOrDigit(c)) {
                return true;
            }
        }
        // INTERSECT became reserved in MySQL 8.0.31 and is absent from the legacy keyword set.
        return "INTERSECT".equalsIgnoreCase(name)
                || (name.charAt(0) >= '0'
                        && name.charAt(0) <= '9'
                        && NUMERIC_LITERAL.matcher(name).matches());
    }

    private static boolean isAutomaticDateTime(Field field, TableMeta meta) {
        if (field.getType() != Types.TIMESTAMP) {
            return false;
        }
        // The multi-UPDATE after image now includes ON UPDATE columns. Old fastjson readers
        // pass the two ISO LocalDateTime strings to Timestamp.valueOf during validation.
        ColumnMeta column = meta.getColumnMeta(field.getName());
        return column != null
                && column.isOnUpdate()
                && (field.getValue() instanceof LocalDateTime
                        || (field.getValue() == null && "DATETIME".equalsIgnoreCase(column.getDataTypeName())));
    }

    protected String buildBeforeImageSQL(TableMeta tableMeta, ArrayList<List<Object>> paramAppenderList) {
        SQLUpdateRecognizer recognizer = (SQLUpdateRecognizer) sqlRecognizer;
        StringBuilder prefix = new StringBuilder("SELECT ");
        StringBuilder suffix = new StringBuilder(" FROM ").append(getFromTableInSQL());
        String whereCondition = buildWhereCondition(recognizer, paramAppenderList);
        String orderByCondition = buildOrderCondition(recognizer, paramAppenderList);
        String limitCondition = buildLimitCondition(recognizer, paramAppenderList);
        if (StringUtils.isNotBlank(whereCondition)) {
            suffix.append(WHERE).append(whereCondition);
        }
        if (StringUtils.isNotBlank(orderByCondition)) {
            suffix.append(" ").append(orderByCondition);
        }
        if (StringUtils.isNotBlank(limitCondition)) {
            suffix.append(" ").append(limitCondition);
        }
        suffix.append(" FOR UPDATE");
        StringJoiner selectSQLJoin = new StringJoiner(", ", prefix.toString(), suffix.toString());
        List<String> needUpdateColumns = getUpdateImageColumns(tableMeta, Collections.singletonList(sqlRecognizer));
        needUpdateColumns.forEach(selectSQLJoin::add);
        return selectSQLJoin.toString();
    }

    @Override
    protected TableRecords afterImage(TableRecords beforeImage) throws SQLException {
        TableMeta tmeta = getTableMeta();
        if (beforeImage == null || beforeImage.size() == 0) {
            return TableRecords.empty(getTableMeta());
        }
        String selectSQL = buildAfterImageSQL(tmeta, beforeImage);
        PreparedStatement pst = null;
        ResultSet rs = null;
        try {
            pst = statementProxy.getConnection().prepareStatement(selectSQL);
            SqlGenerateUtils.setParamForPk(beforeImage.pkRows(), getTableMeta().getPrimaryKeyOnlyName(), pst);
            rs = pst.executeQuery();
            return TableRecords.buildRecords(tmeta, rs);
        } finally {
            IOUtil.close(rs, pst);
        }
    }

    private String buildAfterImageSQL(TableMeta tableMeta, TableRecords beforeImage) throws SQLException {
        StringJoiner selectSQLJoiner = new StringJoiner(", ", "SELECT ", " FROM " + getFromTableInSQL() + " WHERE ");
        List<String> needUpdateColumns = getUpdateImageColumns(tableMeta, Collections.singletonList(sqlRecognizer));
        needUpdateColumns.forEach(selectSQLJoiner::add);
        return SqlGenerateUtils.buildSQLByPKs(
                selectSQLJoiner.toString(),
                "",
                getUpdateImagePkColumns(tableMeta),
                beforeImage.pkRows().size(),
                getDbType());
    }
}
