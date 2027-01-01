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
package org.apache.seata.sqlparser.util;

import org.apache.seata.common.util.CollectionUtils;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.sqlparser.EscapeHandler;
import org.apache.seata.sqlparser.EscapeHandlerFactory;
import org.apache.seata.sqlparser.struct.TableMeta;

import java.util.ArrayList;
import java.util.List;

/**
 * column utils
 *
 */
public final class ColumnUtils {

    /**
     * Render a physical column name, not a qualified SQL expression. In the MySQL family,
     * quote the complete name even if it is not in the static keyword list.
     * @param columnName physical column name
     * @param dbType database type
     * @return SQL column identifier
     */
    public static String escapePhysicalColumnName(String columnName, String dbType) {
        if (isMySQLFamily(dbType)) {
            return "`" + columnName.replace("`", "``") + "`";
        }
        return addEscape(columnName, dbType);
    }

    /**
     * Undo fields normally contain physical names from JDBC metadata. Older/custom callers may
     * supply already quoted names; use metadata to disambiguate a literal quote from SQL quoting.
     */
    public static String escapeUndoColumnName(String name, String dbType, TableMeta tableMeta) {
        if (!isMySQLFamily(dbType)
                || tableMeta == null
                || tableMeta.getAllColumns().isEmpty()) {
            return addEscape(name, dbType);
        }
        return escapePhysicalColumnName(resolveUndoColumnName(name, tableMeta), dbType);
    }

    /** Prefer a physical MySQL column, even when its name itself contains surrounding backticks. */
    public static String resolveUndoColumnName(String name, TableMeta tableMeta) {
        if (name.length() >= 2
                && name.charAt(0) == '`'
                && name.charAt(name.length() - 1) == '`'
                && !tableMeta.getAllColumns().containsKey(name)) {
            String unquoted = name.substring(1, name.length() - 1).replace("``", "`");
            if (tableMeta.getAllColumns().containsKey(unquoted)) {
                return unquoted;
            }
        }
        return name;
    }

    public static boolean isMySQLFamily(String dbType) {
        return JdbcConstants.MYSQL.equals(dbType)
                || JdbcConstants.MARIADB.equals(dbType)
                || JdbcConstants.POLARDBX.equals(dbType);
    }

    /**
     * del escape by db type
     *
     * @param cols   the cols
     * @param dbType the db type
     * @return list
     */
    public static List<String> delEscape(List<String> cols, String dbType) {
        if (CollectionUtils.isEmpty(cols)) {
            return cols;
        }
        List<String> newCols = new ArrayList<>(cols.size());
        for (int i = 0, len = cols.size(); i < len; i++) {
            String col = cols.get(i);
            col = delEscape(col, dbType);
            newCols.add(col);
        }
        return newCols;
    }

    /**
     * del escape by escape
     *
     * @param colName the column name
     * @param dbType  the dbType
     * @return string string
     */
    public static String delEscape(String colName, String dbType) {
        EscapeHandler escapeHandler = EscapeHandlerFactory.getEscapeHandler(dbType);
        return escapeHandler.delColNameEscape(colName);
    }

    /**
     * if necessary, add escape by db type
     * <pre>
     * mysql:
     *   only deal with keyword.
     * postgresql:
     *   only deal with keyword, contains uppercase character.
     * oracle:
     *   only deal with keyword, not full uppercase character.
     * </pre>
     *
     * @param cols   the column name list
     * @param dbType the db type
     * @return list list
     */
    public static List<String> addEscape(List<String> cols, String dbType) {
        if (CollectionUtils.isEmpty(cols)) {
            return cols;
        }
        List<String> newCols = new ArrayList<>(cols.size());
        for (int i = 0, len = cols.size(); i < len; i++) {
            String col = cols.get(i);
            col = addEscape(col, dbType);
            newCols.add(col);
        }
        return newCols;
    }

    /**
     * if necessary, add escape
     *
     * @param colName the column name
     * @param dbType  the dbType
     * @return colName
     */
    public static String addEscape(String colName, String dbType) {
        return addEscape(colName, dbType, null);
    }

    /**
     * if necessary, add escape
     *
     * @param colName the column name
     * @param dbType  the dbType
     * @param tableMeta  the tableMeta
     * @return colName
     */
    public static String addEscape(String colName, String dbType, TableMeta tableMeta) {
        if (StringUtils.isBlank(colName)) {
            return colName;
        }
        EscapeHandler escapeHandler = EscapeHandlerFactory.getEscapeHandler(dbType);
        return escapeHandler.addColNameEscape(colName, tableMeta);
    }
}
