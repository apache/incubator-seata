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
package org.apache.seata.common.util;

/**
 * SQL for a database type not handled by {@link PageUtil}.
 *
 * <p>Annotate the implementation with {@code @LoadLevel(name = "mydb")} and list its fully qualified
 * class name in {@code META-INF/seata/org.apache.seata.common.util.PageSqlDialect}. The name must
 * match the configured database type. Built-in SQL takes precedence.
 *
 * <p>Page and count queries must preserve the source query's parameter order. Each time predicate
 * must contain a single {@code ?} bound to epoch seconds. Return the predicate alone, without
 * {@code AND} or {@code WHERE}. {@link PageUtil} supplies the conjunction and whitespace.
 */
public interface PageSqlDialect {

    /** Return the requested page, starting at page number one. */
    String pageSql(String sourceSql, int pageNum, int pageSize);

    /** Count all rows matching the unpaginated source query. */
    String countSql(String sourceSql);

    /** Inclusive lower bound for an epoch millisecond column. */
    String getTimeStartPredicate(String timeColumnName);

    /** Inclusive upper bound for an epoch millisecond column. */
    String getTimeEndPredicate(String timeColumnName);

    /** Inclusive lower bound for a datetime column. */
    String getDateTimeStartPredicate(String timeColumnName);

    /** Inclusive upper bound for a datetime column. */
    String getDateTimeEndPredicate(String timeColumnName);
}
