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
package org.apache.seata.sqlparser.druid;

import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGInsertStatement;
import com.alibaba.druid.sql.dialect.postgresql.visitor.PGASTVisitorAdapter;
import org.apache.seata.common.util.CollectionUtils;

/**
 * Finds a PostgreSQL INSERT ... ON CONFLICT anywhere in a statement, including WITH clauses.
 * Kept in its own class so the druid visitor types are only loaded when it is used.
 */
final class PostgresqlConflictInsertFinder extends PGASTVisitorAdapter {
    private boolean found;

    private PostgresqlConflictInsertFinder() {}

    static boolean containsConflictInsert(SQLStatement statement) {
        PostgresqlConflictInsertFinder finder = new PostgresqlConflictInsertFinder();
        statement.accept(finder);
        return finder.found;
    }

    @Override
    public boolean visit(PGInsertStatement insert) {
        if (insert.isOnConflictDoNothing()
                || CollectionUtils.isNotEmpty(insert.getOnConflictTarget())
                || insert.getOnConflictConstraint() != null
                || CollectionUtils.isNotEmpty(insert.getOnConflictUpdateSetItems())) {
            found = true;
        }
        return !found;
    }
}
