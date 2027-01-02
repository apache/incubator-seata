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
package org.apache.seata.sqlparser.druid.mysql;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.expr.SQLValuableExpr;
import com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.parser.MySqlLexer;
import com.alibaba.druid.sql.dialect.mysql.visitor.MySqlOutputVisitor;
import com.alibaba.druid.sql.parser.Token;
import org.apache.seata.common.exception.NotSupportYetException;
import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.sqlparser.JoinRecognizer;
import org.apache.seata.sqlparser.ParametersHolder;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.SQLUpdateRecognizer;
import org.apache.seata.sqlparser.util.ColumnUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The type My sql update recognizer.
 *
 */
public class MySQLUpdateRecognizer extends BaseMySQLRecognizer implements SQLUpdateRecognizer, JoinRecognizer {

    private final MySqlUpdateStatement ast;

    private List<String> imageColumnNames;
    private AnsiTargets ansiTargets;
    private int statementIndex;

    private Map<String, String> tableName2AliasMap = Collections.emptyMap();

    /**
     * Instantiates a new My sql update recognizer.
     *
     * @param originalSQL the original sql
     * @param ast         the ast
     */
    public MySQLUpdateRecognizer(String originalSQL, SQLStatement ast) {
        super(originalSQL);
        this.ast = (MySqlUpdateStatement) ast;
    }

    @Override
    public SQLType getSQLType() {
        SQLTableSource tableSource = this.ast.getTableSource();
        if (tableSource instanceof SQLExprTableSource) {
            return SQLType.UPDATE;
        } else if (tableSource instanceof SQLJoinTableSource) {
            return SQLType.UPDATE_JOIN;
        } else {
            throw new NotSupportYetException("not support update table source with unknow");
        }
    }

    @Override
    public List<String> getUpdateColumns() {
        return getAstUpdateColumns();
    }

    private List<String> getAstUpdateColumns() {
        List<SQLUpdateSetItem> updateSetItems = ast.getItems();
        List<String> list = new ArrayList<>(updateSetItems.size());
        for (SQLUpdateSetItem updateSetItem : updateSetItems) {
            SQLExpr expr = updateSetItem.getColumn();
            if (expr instanceof SQLIdentifierExpr) {
                list.add(((SQLIdentifierExpr) expr).getName());
            } else if (expr instanceof SQLPropertyExpr) {
                // This is alias case, like UPDATE xxx_tbl a SET a.name = ? WHERE a.id = ?
                SQLExpr owner = ((SQLPropertyExpr) expr).getOwner();
                if (owner instanceof SQLIdentifierExpr) {
                    list.add(((SQLIdentifierExpr) owner).getName() + "." + ((SQLPropertyExpr) expr).getName());
                    // This is table Field Full path, like update xxx_database.xxx_tbl set
                    // xxx_database.xxx_tbl.xxx_field...
                } else if (((SQLPropertyExpr) expr).getOwnerName().split("\\.").length > 1) {
                    list.add(((SQLPropertyExpr) expr).getOwnerName() + "." + ((SQLPropertyExpr) expr).getName());
                }
            } else {
                wrapSQLParsingException(expr);
            }
        }
        return list;
    }

    @Override
    public List<Object> getUpdateValues() {
        List<SQLUpdateSetItem> updateSetItems = ast.getItems();
        List<Object> list = new ArrayList<>(updateSetItems.size());
        for (SQLUpdateSetItem updateSetItem : updateSetItems) {
            SQLExpr expr = updateSetItem.getValue();
            if (expr instanceof SQLValuableExpr) {
                list.add(((SQLValuableExpr) expr).getValue());
            } else if (expr instanceof SQLVariantRefExpr) {
                list.add(new VMarker());
            } else {
                wrapSQLParsingException(expr);
            }
        }
        return list;
    }

    @Override
    public List<String> getUpdateColumnsUnEscape() {
        List<String> updateColumns = getUpdateColumns();
        return ColumnUtils.delEscape(updateColumns, getDbType());
    }

    @Override
    public List<String> getUpdateColumnNamesForImage() {
        if (!(ast.getTableSource() instanceof SQLExprTableSource)) {
            return null;
        }
        if (imageColumnNames == null) {
            imageColumnNames = resolveImageColumns();
        }
        return imageColumnNames;
    }

    private List<String> resolveImageColumns() {
        // Only subclasses can override the legacy column hooks.
        if (getClass() != MySQLUpdateRecognizer.class) {
            List<String> astColumns = getAstUpdateColumns();
            if (!astColumns.equals(getUpdateColumns())
                    || !ColumnUtils.delEscape(astColumns, getDbType()).equals(getUpdateColumnsUnEscape())) {
                return null;
            }
        }
        List<SQLUpdateSetItem> items = ast.getItems();
        if (items.size() == 1) {
            return Collections.singletonList(imageColumnName(items.get(0).getColumn()));
        }
        List<String> names = new ArrayList<>(items.size());
        for (SQLUpdateSetItem item : items) {
            names.add(imageColumnName(item.getColumn()));
        }
        return Collections.unmodifiableList(names);
    }

    // This is one AST identifier, not a qualified SQL expression.
    private String imageColumnName(SQLExpr column) {
        String name;
        if (column instanceof SQLIdentifierExpr) {
            name = ((SQLIdentifierExpr) column).getName();
        } else if (column instanceof SQLPropertyExpr) {
            name = ((SQLPropertyExpr) column).getName();
        } else {
            wrapSQLParsingException(column);
            return null;
        }
        int last = name.length() - 1;
        if (last > 0 && name.charAt(0) == '`' && name.charAt(last) == '`') {
            return name.substring(1, last).replace("``", "`");
        }
        if (last > 0 && name.charAt(0) == '"' && name.charAt(last) == '"') {
            // Only a backslash can make the SET target ambiguous. Quoted predicates
            // request the same lexer pass independently when their SQL is rendered.
            AnsiTargets identifiers = quotedIdentifiers();
            if (identifiers.firstBackslash >= 0) {
                identifiers.check(getOriginalSQL());
            }
            return name.substring(1, last).replace("\\\"", "\"");
        }
        return name;
    }

    /** All recognizers in a batch share the original SQL. Scan it at most once. */
    public static void prepareBatchIdentifiers(String sql, List<SQLRecognizer> recognizers) {
        AnsiTargets targets = new AnsiTargets(sql);
        for (int i = 0; i < recognizers.size(); i++) {
            SQLRecognizer recognizer = recognizers.get(i);
            if (recognizer instanceof MySQLUpdateRecognizer) {
                MySQLUpdateRecognizer update = (MySQLUpdateRecognizer) recognizer;
                update.ansiTargets = targets;
                update.statementIndex = i;
            }
        }
    }

    private AnsiTargets quotedIdentifiers() {
        if (ansiTargets == null) {
            ansiTargets = new AnsiTargets(getOriginalSQL());
        }
        return ansiTargets;
    }

    // Druid renders WHERE "id" = ? as WHERE 'id' = ?. Keep the visitor for validation
    // and parameter collection, but let MySQL interpret the original quotes in its session mode.
    private String preserveConditionQuotes(String rendered, Token clause) {
        if (rendered.isEmpty()
                || !(ast.getTableSource() instanceof SQLExprTableSource)
                || (rendered.indexOf('\'') < 0 && rendered.indexOf('"') < 0)
                || (ansiTargets == null && getOriginalSQL().indexOf('"') < 0)) {
            return rendered;
        }
        AnsiTargets identifiers = quotedIdentifiers();
        identifiers.check(getOriginalSQL());
        Map<Integer, String> conditions = clause == Token.WHERE ? identifiers.where : identifiers.orderBy;
        return conditions.getOrDefault(statementIndex, rendered);
    }

    private static final class AnsiTargets {
        private final int firstBackslash;
        private boolean checked;
        private Map<Integer, String> where = Collections.emptyMap();
        private Map<Integer, String> orderBy = Collections.emptyMap();

        AnsiTargets(String sql) {
            checked = sql.indexOf('"') < 0;
            firstBackslash = checked ? -1 : sql.indexOf('\\');
        }

        void check(String sql) {
            if (!checked) {
                checkTargets(sql, firstBackslash);
                checked = true;
            }
        }

        // Druid normalizes escapes, so two different tokens can have the same stringVal().
        // Only the last identifier on the left of a top-level SET assignment is a target.
        private void checkTargets(String sql, int slash) {
            MySqlLexer lexer = new MySqlLexer(sql, false, false);
            int depth = 0;
            boolean target = false;
            Token previous = null;
            int statement = -1;
            int start = 0;
            int end = 0;
            boolean quoted = false;
            Token clause = null;
            while (true) {
                lexer.nextToken();
                Token token = lexer.token();
                if (token == Token.ERROR) {
                    throw new NotSupportYetException("Cannot resolve quoted UPDATE columns");
                }
                // A keyword after a qualifier is a column name, e.g. s.order.
                if (token == Token.EOF || (depth == 0 && previous != Token.DOT && startsClause(token))) {
                    // Exclude trailing line comments so they cannot swallow OR or FOR UPDATE.
                    if (quoted) {
                        saveCondition(
                                clause, statement, sql.substring(start, end).trim());
                    }
                    if (token == Token.EOF) {
                        return;
                    }
                    clause = token;
                    start = token == Token.ORDER ? lexer.pos() - "ORDER".length() : lexer.pos();
                    quoted = false;
                    target = token == Token.SET;
                    if (target) {
                        statement++;
                    }
                } else if (token == Token.LITERAL_ALIAS && (clause == Token.WHERE || clause == Token.ORDER)) {
                    quoted = true;
                }
                if (token == Token.LPAREN) {
                    depth++;
                } else if (token == Token.RPAREN) {
                    depth--;
                } else if (depth == 0) {
                    if (token == Token.COMMA) {
                        target = clause == Token.SET;
                    } else if (token == Token.EQ || token == Token.COLONEQ) {
                        target = false;
                    } else if (target && token == Token.LITERAL_ALIAS && slash >= 0 && slash < lexer.pos()) {
                        do {
                            lexer.nextToken();
                        } while (lexer.token() == Token.LINE_COMMENT
                                || lexer.token() == Token.MULTI_LINE_COMMENT
                                || lexer.token() == Token.HINT);
                        if (lexer.token() != Token.DOT) {
                            throw new NotSupportYetException("Cannot safely resolve backslash in quoted UPDATE column");
                        }
                    }
                }
                if (slash >= 0 && slash < lexer.pos()) {
                    slash = sql.indexOf('\\', lexer.pos());
                }
                if (token != Token.LINE_COMMENT && token != Token.MULTI_LINE_COMMENT && token != Token.HINT) {
                    previous = lexer.token();
                    end = lexer.pos();
                }
            }
        }

        private void saveCondition(Token clause, int statement, String condition) {
            if (clause == Token.WHERE) {
                if (where.isEmpty()) {
                    where = new HashMap<>();
                }
                where.put(statement, condition);
            } else {
                if (orderBy.isEmpty()) {
                    orderBy = new HashMap<>();
                }
                orderBy.put(statement, condition);
            }
        }

        private static boolean startsClause(Token token) {
            return token == Token.SET
                    || token == Token.WHERE
                    || token == Token.ORDER
                    || token == Token.LIMIT
                    || token == Token.SEMI;
        }
    }

    @Override
    public String getWhereCondition(
            final ParametersHolder parametersHolder, final ArrayList<List<Object>> paramAppenderList) {
        SQLExpr where = ast.getWhere();
        return preserveConditionQuotes(
                super.getWhereCondition(where, parametersHolder, paramAppenderList), Token.WHERE);
    }

    @Override
    public String getWhereCondition() {
        SQLExpr where = ast.getWhere();
        return preserveConditionQuotes(super.getWhereCondition(where), Token.WHERE);
    }

    @Override
    public String getTableAlias() {
        return ast.getTableSource().getAlias();
    }

    @Override
    public String getTableName() {
        SQLTableSource tableSource = this.ast.getTableSource();
        if (tableSource instanceof SQLExprTableSource) {
            return visitTableName((SQLExprTableSource) tableSource);
        } else if (tableSource instanceof SQLJoinTableSource) {
            // update join sql,like update t1 inner join t2 on t1.id = t2.id set name = ?, age = ?
            final int minTableNum = 2;
            if (tableName2AliasMap.isEmpty()) {
                tableName2AliasMap = new HashMap<>(4);
            }
            StringBuilder joinTables = new StringBuilder();
            joinTables.append(tableSource.toString());
            tableName2AliasMap.put(tableSource.toString(), tableSource.getAlias());
            this.getTableNames(tableSource, joinTables);
            if (joinTables.toString().split(MULTI_TABLE_NAME_SEPERATOR).length < minTableNum + 1) {
                throw new ShouldNeverHappenException(
                        "should get at least two table name for update join table source:" + tableSource.toString());
            }
            // will return union table view name and single table names which linked by "#", like t1 inner join t2 on
            // t1.id = t2.id#t1#t2
            return joinTables.toString();
        } else {
            throw new NotSupportYetException("not support the syntax of update with unknow");
        }
    }

    @Override
    public String getTableAlias(String tableName) {
        return tableName2AliasMap.get(tableName);
    }

    @Override
    public String getLimitCondition() {
        SQLLimit limit = ast.getLimit();
        return super.getLimitCondition(limit);
    }

    @Override
    public String getLimitCondition(ParametersHolder parametersHolder, ArrayList<List<Object>> paramAppenderList) {
        SQLLimit limit = ast.getLimit();
        return super.getLimitCondition(limit, parametersHolder, paramAppenderList);
    }

    @Override
    public String getOrderByCondition() {
        SQLOrderBy sqlOrderBy = ast.getOrderBy();
        return preserveConditionQuotes(super.getOrderByCondition(sqlOrderBy), Token.ORDER);
    }

    @Override
    public String getOrderByCondition(ParametersHolder parametersHolder, ArrayList<List<Object>> paramAppenderList) {
        SQLOrderBy sqlOrderBy = ast.getOrderBy();
        return preserveConditionQuotes(
                super.getOrderByCondition(sqlOrderBy, parametersHolder, paramAppenderList), Token.ORDER);
    }

    @Override
    public String getJoinCondition(ParametersHolder parametersHolder, ArrayList<List<Object>> paramAppenderList) {
        if (!(ast.getTableSource() instanceof SQLJoinTableSource)) {
            return "";
        }
        SQLExpr joinCondition = ((SQLJoinTableSource) ast.getTableSource()).getCondition();
        return super.getJoinCondition(joinCondition, parametersHolder, paramAppenderList);
    }

    @Override
    protected SQLStatement getAst() {
        return ast;
    }

    private void getTableNames(SQLTableSource tableSource, StringBuilder tableNames) {
        if (tableSource instanceof SQLJoinTableSource) {
            // a:get left
            SQLTableSource left = ((SQLJoinTableSource) tableSource).getLeft();
            if (left instanceof SQLJoinTableSource) {
                this.getTableNames(left, tableNames);
            } else {
                tableNames.append(MULTI_TABLE_NAME_SEPERATOR);
                String tableName = visitTableName((SQLExprTableSource) left);
                tableNames.append(tableName);
                tableName2AliasMap.put(tableName, left.getAlias());
            }
            // b:get right
            SQLTableSource right = ((SQLJoinTableSource) tableSource).getRight();
            if (right instanceof SQLJoinTableSource) {
                this.getTableNames(right, tableNames);
            } else {
                tableNames.append(MULTI_TABLE_NAME_SEPERATOR);
                String tableName = visitTableName((SQLExprTableSource) right);
                tableNames.append(tableName);
                tableName2AliasMap.put(tableName, right.getAlias());
            }
        } else {
            tableNames.append(MULTI_TABLE_NAME_SEPERATOR);
            String tableName = visitTableName((SQLExprTableSource) tableSource);
            tableNames.append(tableName);
            tableName2AliasMap.put(tableName, tableSource.getAlias());
        }
    }

    private String visitTableName(SQLExprTableSource tableSource) {
        StringBuilder tableName = new StringBuilder();
        MySqlOutputVisitor visitor = new MySqlOutputVisitor(tableName) {

            @Override
            public boolean visit(SQLExprTableSource x) {
                printTableSourceExpr(x.getExpr());
                return false;
            }
        };
        visitor.visit(tableSource);
        return tableName.toString();
    }
}
