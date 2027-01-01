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
package org.apache.seata.sqlparser;

import java.util.Collection;
import java.util.List;

/**
 * The interface Sql insert recognizer.
 *
 */
public interface SQLInsertRecognizer extends SQLRecognizer {

    /**
     * insert columns is empty.
     * @return true: empty. false: not empty.
     */
    boolean insertColumnsIsEmpty();

    /**
     * Gets insert columns.
     *
     * @return the insert columns
     */
    List<String> getInsertColumns();

    /**
     * Gets insert rows.
     *
     * @param primaryKeyIndex insert sql primary key index.
     * @return the insert rows
     */
    List<List<Object>> getInsertRows(Collection<Integer> primaryKeyIndex);

    /**
     * Locate the JDBC parameter for a VALUES item without interpreting a quoted '?' as a parameter.
     *
     * @param row zero-based VALUES row
     * @param column zero-based position within the row
     * @return one-based JDBC index, -1 for a non-parameter, or 0 if the parser does not expose indexes
     */
    default int getInsertParameterIndex(int row, int column) {
        return 0;
    }

    /**
     * Gets insert
     *
     * @return  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
     */
    List<String> getInsertParamsValue();

    /**
     * Gets DuplicateKey columns.
     *
     * @return the duplicateKey columns
     */
    List<String> getDuplicateKeyUpdate();

    /**
     * Gets insert columns is Simplified.
     *
     * @return (`a`, `b`, `c`)  ->  (a, b, c)
     */
    List<String> getInsertColumnsUnEscape();
}
