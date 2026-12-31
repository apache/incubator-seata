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

import org.apache.seata.sqlparser.EscapeHandler;
import org.apache.seata.sqlparser.EscapeHandlerFactory;
import org.apache.seata.sqlparser.SQLUpdateRecognizer;
import org.apache.seata.sqlparser.struct.ColumnMeta;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class ColumnUtilsTest {

    @ParameterizedTest
    @ValueSource(strings = {JdbcConstants.MYSQL, JdbcConstants.MARIADB, JdbcConstants.POLARDBX})
    void quotesPhysicalIdentifiersAsSingleNames(String dbType) {
        assertTrue(ColumnUtils.isMySQLFamily(dbType));
        assertEquals("`price`", ColumnUtils.escapePhysicalColumnName("price", dbType));
        assertEquals("`1E3`", ColumnUtils.escapePhysicalColumnName("1E3", dbType));
        assertEquals("`sku.price`", ColumnUtils.escapePhysicalColumnName("sku.price", dbType));
        assertEquals("`a``b`", ColumnUtils.escapePhysicalColumnName("a`b", dbType));
    }

    @ParameterizedTest
    @ValueSource(strings = {JdbcConstants.MYSQL, JdbcConstants.MARIADB, JdbcConstants.POLARDBX})
    void resolvesLegacyUndoNamesWithoutLosingLiteralQuotes(String dbType) {
        TableMeta meta = new TableMeta();
        meta.getAllColumns().put("DESC", new ColumnMeta());
        meta.getAllColumns().put("a`b", new ColumnMeta());
        meta.getAllColumns().put("sku.price", new ColumnMeta());

        assertEquals("`desc`", ColumnUtils.escapeUndoColumnName("`desc`", dbType, meta));
        assertEquals("`a``b`", ColumnUtils.escapeUndoColumnName("`a``b`", dbType, meta));
        assertEquals("`sku.price`", ColumnUtils.escapeUndoColumnName("sku.price", dbType, meta));
        assertEquals("`x`", ColumnUtils.escapeUndoColumnName("x", dbType, meta));
        assertEquals("```prefix`", ColumnUtils.escapeUndoColumnName("`prefix", dbType, meta));
        assertEquals("```absent```", ColumnUtils.escapeUndoColumnName("`absent`", dbType, meta));

        meta.getAllColumns().put("`DESC`", new ColumnMeta());
        assertEquals("```desc```", ColumnUtils.escapeUndoColumnName("`desc`", dbType, meta));
    }

    @Test
    void fallsBackToDialectHandlerForLegacyOrUnavailableMetadata() {
        // Dialect handlers are supplied by downstream parser modules. Verify the core utility's delegation.
        EscapeHandler mysql = mock(EscapeHandler.class);
        EscapeHandler postgresql = mock(EscapeHandler.class);
        when(mysql.addColNameEscape("desc", null)).thenReturn("`desc`");
        when(postgresql.addColNameEscape("MixedCase", null)).thenReturn("\"MixedCase\"");
        try (MockedStatic<EscapeHandlerFactory> factory = mockStatic(EscapeHandlerFactory.class)) {
            factory.when(() -> EscapeHandlerFactory.getEscapeHandler(JdbcConstants.MYSQL))
                    .thenReturn(mysql);
            factory.when(() -> EscapeHandlerFactory.getEscapeHandler(JdbcConstants.POSTGRESQL))
                    .thenReturn(postgresql);

            assertFalse(ColumnUtils.isMySQLFamily(JdbcConstants.POSTGRESQL));
            assertEquals("\"MixedCase\"", ColumnUtils.escapePhysicalColumnName("MixedCase", JdbcConstants.POSTGRESQL));
            assertEquals(
                    "\"MixedCase\"",
                    ColumnUtils.escapeUndoColumnName("MixedCase", JdbcConstants.POSTGRESQL, new TableMeta()));
            assertEquals("`desc`", ColumnUtils.escapeUndoColumnName("desc", JdbcConstants.MYSQL, null));
            assertEquals("`desc`", ColumnUtils.escapeUndoColumnName("desc", JdbcConstants.MYSQL, new TableMeta()));
        }
    }

    @Test
    void existingUpdateRecognizerDefaultsToLegacyProjection() {
        SQLUpdateRecognizer recognizer = mock(SQLUpdateRecognizer.class, CALLS_REAL_METHODS);
        assertNull(recognizer.getUpdateColumnNamesForImage());
    }
}
