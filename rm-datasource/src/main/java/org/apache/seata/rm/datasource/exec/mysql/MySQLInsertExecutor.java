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
package org.apache.seata.rm.datasource.exec.mysql;

import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.common.loader.LoadLevel;
import org.apache.seata.common.loader.Scope;
import org.apache.seata.common.util.IOUtil;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.rm.datasource.ConnectionProxy;
import org.apache.seata.rm.datasource.StatementProxy;
import org.apache.seata.rm.datasource.exec.BaseInsertExecutor;
import org.apache.seata.rm.datasource.exec.StatementCallback;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.Defaultable;
import org.apache.seata.sqlparser.struct.Null;
import org.apache.seata.sqlparser.struct.SqlMethodExpr;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * The type My sql insert executor.
 *
 */
@LoadLevel(name = JdbcConstants.MYSQL, scope = Scope.PROTOTYPE)
public class MySQLInsertExecutor extends BaseInsertExecutor implements Defaultable {

    protected final Logger logger = LoggerFactory.getLogger(getClass());

    private static final Pattern YEAR_DIGITS = Pattern.compile("[0-9]{1,4}");

    /**
     * the modify for test
     */
    public static final String ERR_SQL_STATE = "S1009";

    /**
     * The cache of auto increment step of database
     * the key is the db's resource id
     * the value is the step
     */
    public static final Map<String, BigDecimal> RESOURCE_ID_STEP_CACHE = new ConcurrentHashMap<>(8);

    /**
     * Instantiates a new Abstract dml base executor.
     *
     * @param statementProxy    the statement proxy
     * @param statementCallback the statement callback
     * @param sqlRecognizer     the sql recognizer
     */
    public MySQLInsertExecutor(
            StatementProxy statementProxy, StatementCallback statementCallback, SQLRecognizer sqlRecognizer) {
        super(statementProxy, statementCallback, sqlRecognizer);
    }

    @Override
    protected Object executeAutoCommitFalse(Object[] args) throws Exception {
        Map<String, List<Object>> keys = getYearKeys();
        return keys == null ? super.executeAutoCommitFalse(args) : executeYearInsert(args, keys);
    }

    /** Resolve YEAR values while the original parameter type is still available. */
    protected Map<String, List<Object>> getYearKeys() {
        if (!JdbcConstants.MYSQL.equalsIgnoreCase(getDbType())) {
            return null;
        }
        Map<String, BiFunction<Object, Integer, Object>> converters = new HashMap<>();
        for (ColumnMeta key : getTableMeta().getPrimaryKeyMap().values()) {
            if ("YEAR".equalsIgnoreCase(key.getDataTypeName())) {
                converters.put(key.getColumnName(), MySQLInsertExecutor::normalizeYear);
            }
        }
        if (converters.isEmpty()) {
            return null;
        }
        return parsePkValuesFromStatement(converters);
    }

    // An omitted AUTO_INCREMENT component or zero can generate a different key. Only rely on
    // the driver's actual key for a single INSERT, never extrapolate a series from LAST_INSERT_ID().
    private String generatedColumn(Map<String, List<Object>> keys, int rows) {
        String generated = null;
        for (ColumnMeta column : getTableMeta().getPrimaryKeyMap().values()) {
            List<Object> values = keys.get(column.getColumnName());
            if (column.isAutoincrement()) {
                if (values == null || values.stream().anyMatch(MySQLInsertExecutor::mayGenerateId)) {
                    if (rows != 1 || sqlRecognizer.getSQLType() != SQLType.INSERT) {
                        throw new NotSupportYetException(
                                "Cannot match generated composite keys in a YEAR batch or upsert");
                    }
                    generated = column.getColumnName();
                }
            } else if (values == null) {
                throw new NotSupportYetException("A complete primary key is required for a YEAR lookup");
            }
        }
        return generated;
    }

    private static boolean mayGenerateId(Object value) {
        return value == null || value instanceof Null || new BigDecimal(value.toString()).signum() == 0;
    }

    protected Object executeYearInsert(Object[] args, Map<String, List<Object>> keys) throws SQLException {
        int rows = keys.values().iterator().next().size();
        String generated = generatedColumn(keys, rows);
        ConnectionProxy connection = statementProxy.getConnectionProxy();
        Savepoint savepoint = connection.setSavepoint();
        try {
            TableRecords before =
                    generated == null ? buildTableRecords(keys, true) : TableRecords.empty(getTableMeta());
            Object result = statementCallback.execute(statementProxy.getTargetStatement(), args);
            if (generated != null) {
                keys.put(generated, getGeneratedKeys(null));
            }
            TableRecords after = buildTableRecords(keys, true);
            recordYearUndo(affectedRows(result), rows, before, after);
            connection.releaseSavepoint(savepoint);
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            // A caller may catch the failure and commit earlier work on the same connection.
            rollbackYearInsert(connection, savepoint, failure);
            throw failure;
        }
    }

    private void rollbackYearInsert(ConnectionProxy connection, Savepoint savepoint, Throwable failure) {
        try {
            connection.rollback(savepoint);
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            // A lost savepoint must not leave a connection free to commit an untracked write.
            try {
                connection.rollback();
            } catch (SQLException transactionFailure) {
                failure.addSuppressed(transactionFailure);
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
    }

    protected void recordYearUndo(long affected, int expected, TableRecords before, TableRecords after)
            throws SQLException {
        // INSERT IGNORE may match existing rows. Even an identical row count cannot prove ownership.
        Set<List<Object>> existing = new HashSet<>();
        for (Row row : before.getRows()) {
            existing.add(fieldValues(row.primaryKeys()));
        }
        after.getRows().removeIf(row -> existing.contains(fieldValues(row.primaryKeys())));
        if (after.size() != affected) {
            throw new SQLException("INSERT count and after-image do not match for a YEAR primary key");
        }
        prepareUndoLog(TableRecords.empty(getTableMeta()), after);
    }

    protected static List<Object> fieldValues(List<Field> fields) {
        List<Object> key = new ArrayList<>(fields.size());
        for (Field field : fields) {
            Object value = field.getValue();
            key.add(value instanceof byte[] ? ByteBuffer.wrap((byte[]) value) : value);
        }
        return key;
    }

    static int normalizeYear(Object value, Integer targetSqlType) {
        // setObject("0", INTEGER) and setString("0") have different storage semantics.
        boolean text = value instanceof String;
        if (targetSqlType != null) {
            switch (targetSqlType) {
                case Types.SMALLINT:
                case Types.INTEGER:
                case Types.BIGINT:
                case Types.NUMERIC:
                case Types.DECIMAL:
                    text = false;
                    break;
                case Types.CHAR:
                case Types.VARCHAR:
                case Types.LONGVARCHAR:
                    if (!text) {
                        throw new NotSupportYetException("Ambiguous conversion to a text YEAR primary key");
                    }
                    break;
                default:
                    throw new NotSupportYetException("Unsupported JDBC type for a YEAR primary key: " + targetSqlType);
            }
        }
        String digits = String.valueOf(value);
        if ((value instanceof String || value instanceof Number)
                && YEAR_DIGITS.matcher(digits).matches()) {
            int year = Integer.parseInt(digits);
            // MySQL stores numeric 0 and '0000' as 0000, but '0' and '00' as 2000.
            if (year == 0) {
                return text && digits.length() != 4 ? 2000 : 0;
            }
            // MySQL expands the two-digit ranges 01..69 and 70..99 into different centuries.
            if (year <= 99) {
                return year < 70 ? 2000 + year : 1900 + year;
            }
            if (year >= 1901 && year <= 2155) {
                return year;
            }
        }
        throw new NotSupportYetException("Cannot determine the stored YEAR primary key");
    }

    private long affectedRows(Object result) throws SQLException {
        long affected;
        if (result instanceof int[]) {
            affected = 0;
            for (int count : (int[]) result) {
                if (count < 0) {
                    throw new SQLException("Unknown affected row count for a YEAR primary key");
                }
                affected += count;
            }
        } else {
            affected = result instanceof Integer ? (Integer) result : statementProxy.getUpdateCount();
        }
        return affected;
    }

    @Override
    public Map<String, List<Object>> getPkValues() throws SQLException {
        Map<String, List<Object>> pkValuesMap = null;
        List<String> pkColumnNameList = getTableMeta().getPrimaryKeyOnlyName();
        boolean isContainsPk = containsPK();
        // when there is only one pk in the table
        if (pkColumnNameList.size() == 1) {
            if (isContainsPk) {
                pkValuesMap = getPkValuesByColumn();
            } else if (containsColumns()) {
                pkValuesMap = getPkValuesByAuto();
            } else {
                pkValuesMap = getPkValuesByColumn();
            }
        } else {
            // when there is multiple pk in the table
            // 1,all pk columns are filled value.
            // 2,the auto increment pk column value is null, and other pk value are not null.
            pkValuesMap = getPkValuesByColumn();
            for (String columnName : pkColumnNameList) {
                if (!pkValuesMap.containsKey(columnName)) {
                    ColumnMeta pkColumnMeta = getTableMeta().getColumnMeta(columnName);
                    if (Objects.nonNull(pkColumnMeta) && pkColumnMeta.isAutoincrement()) {
                        // 3,the auto increment pk column is not exits in sql, and other pk are exits also the value is
                        // not null.
                        pkValuesMap.putAll(getPkValuesByAuto());
                    }
                }
            }
        }
        return pkValuesMap;
    }

    /**
     * the modify for test
     */
    public Map<String, List<Object>> getPkValuesByAuto() throws SQLException {
        // PK is just auto generated
        Map<String, List<Object>> pkValuesMap = new HashMap<>(8);
        Map<String, ColumnMeta> pkMetaMap = getTableMeta().getPrimaryKeyMap();
        String autoColumnName = null;
        for (Map.Entry<String, ColumnMeta> entry : pkMetaMap.entrySet()) {
            if (entry.getValue().isAutoincrement()) {
                autoColumnName = entry.getKey();
                break;
            }
        }
        if (StringUtils.isBlank(autoColumnName)) {
            throw new ShouldNeverHappenException("auto increment column not exist");
        }

        ResultSet genKeys = null;
        boolean isManualCloseResultSet = false;
        try {
            genKeys = statementProxy.getGeneratedKeys();
        } catch (SQLException e) {
            // java.sql.SQLException: Generated keys not requested. You need to
            // specify Statement.RETURN_GENERATED_KEYS to
            // Statement.executeUpdate() or Connection.prepareStatement().
            if (ERR_SQL_STATE.equalsIgnoreCase(e.getSQLState())) {
                logger.error(
                        "Fail to get auto-generated keys, use 'SELECT LAST_INSERT_ID()' instead. Be cautious, statement could be polluted. Recommend you set the statement to return generated keys.");
                int updateCount = statementProxy.getUpdateCount();
                try {
                    genKeys = statementProxy.getTargetStatement().executeQuery("SELECT LAST_INSERT_ID()");
                    // If there is batch insert
                    // do auto increment base LAST_INSERT_ID and variable `auto_increment_increment`
                    if (updateCount > 1 && canAutoIncrement(pkMetaMap)) {
                        genKeys.next();
                        BigDecimal firstId = new BigDecimal(genKeys.getString(1));
                        return autoGeneratePks(firstId, autoColumnName, updateCount);
                    } else {
                        isManualCloseResultSet = true;
                    }
                } finally {
                    if (!isManualCloseResultSet) {
                        IOUtil.close(genKeys);
                    }
                }
            } else {
                throw e;
            }
        }
        List<Object> pkValues = new ArrayList<>();
        while (genKeys.next()) {
            Object v = genKeys.getObject(1);
            pkValues.add(v);
        }
        try {
            genKeys.beforeFirst();
        } catch (SQLException e) {
            logger.warn("Fail to reset ResultSet cursor. can not get primary key value");
        } finally {
            if (isManualCloseResultSet) {
                IOUtil.close(genKeys);
            }
        }
        pkValuesMap.put(autoColumnName, pkValues);
        return pkValuesMap;
    }

    @Override
    public Map<String, List<Object>> getPkValuesByColumn() throws SQLException {
        Map<String, List<Object>> pkValuesMap = getYearKeys();
        if (pkValuesMap == null) {
            pkValuesMap = parsePkValuesFromStatement();
        }
        Set<String> keySet = new HashSet<>(pkValuesMap.keySet());
        // auto increment
        for (String pkKey : keySet) {
            List<Object> pkValues = pkValuesMap.get(pkKey);
            // pk auto generated while single insert primary key is expression
            if (pkValues.size() == 1 && (pkValues.get(0) instanceof SqlMethodExpr)) {
                pkValuesMap.putAll(getPkValuesByAuto());
            }
            // pk auto generated while column exists and value is null
            else if (!pkValues.isEmpty() && pkValues.get(0) instanceof Null) {
                pkValuesMap.putAll(getPkValuesByAuto());
            }
        }
        return pkValuesMap;
    }

    @Deprecated
    @SuppressWarnings("lgtm[java/database-resource-leak]")
    @Override
    public List<Object> getPkValuesByDefault() throws SQLException {
        // mysql default keyword the logic not support. (sample: insert into test(id, name) values(default, 'xx'))
        throw new NotSupportYetException();
    }

    @SuppressWarnings("lgtm[java/database-resource-leak]")
    @Override
    public List<Object> getPkValuesByDefault(String pkKey) throws SQLException {
        // mysql default keyword the logic not support. (sample: insert into test(id, name) values(default, 'xx'))
        throw new NotSupportYetException();
    }

    protected Map<String, List<Object>> autoGeneratePks(BigDecimal cursor, String autoColumnName, Integer updateCount)
            throws SQLException {
        BigDecimal step = BigDecimal.ONE;
        String resourceId =
                statementProxy.getConnectionProxy().getDataSourceProxy().getResourceId();
        if (RESOURCE_ID_STEP_CACHE.containsKey(resourceId)) {
            step = RESOURCE_ID_STEP_CACHE.get(resourceId);
        } else {
            ResultSet increment = null;
            try {
                increment = statementProxy
                        .getTargetStatement()
                        .executeQuery("SHOW VARIABLES LIKE 'auto_increment_increment'");

                increment.next();
                step = new BigDecimal(increment.getString(2));
                RESOURCE_ID_STEP_CACHE.put(resourceId, step);
            } finally {
                IOUtil.close(increment);
            }
        }

        List<Object> pkValues = new ArrayList<>();
        for (int i = 0; i < updateCount; i++) {
            pkValues.add(cursor);
            cursor = cursor.add(step);
        }

        Map<String, List<Object>> pkValuesMap = new HashMap<>(1, 1.001f);
        pkValuesMap.put(autoColumnName, pkValues);
        return pkValuesMap;
    }

    protected boolean canAutoIncrement(Map<String, ColumnMeta> primaryKeyMap) {
        if (primaryKeyMap.size() != 1) {
            return false;
        }

        for (ColumnMeta pk : primaryKeyMap.values()) {
            return pk.isAutoincrement();
        }
        return false;
    }
}
