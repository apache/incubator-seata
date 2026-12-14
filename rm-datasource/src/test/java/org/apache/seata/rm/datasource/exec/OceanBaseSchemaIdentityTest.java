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

import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.sqlparser.SQLRecognizer;
import org.apache.seata.sqlparser.SQLType;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.util.JdbcConstants;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OceanBaseSchemaIdentityTest {

    @Test
    void lockKeyIncludesResolvedSchema() {
        Field field = mock(Field.class);
        when(field.getValue()).thenReturn("1");
        TableMeta tableMeta = mock(TableMeta.class);
        when(tableMeta.getTableName()).thenReturn("ORDERS");
        when(tableMeta.getOriginalTableName()).thenReturn("app_a.orders");
        when(tableMeta.getPrimaryKeyOnlyName()).thenReturn(Collections.singletonList("ID"));
        TableRecords tableRecords = mock(TableRecords.class);
        when(tableRecords.getTableMeta()).thenReturn(tableMeta);
        when(tableRecords.size()).thenReturn(1);
        when(tableRecords.pkRows()).thenReturn(Collections.singletonList(Collections.singletonMap("ID", field)));
        BaseTransactionalExecutor executor = mock(BaseTransactionalExecutor.class);
        when(executor.buildLockKey(tableRecords)).thenCallRealMethod();
        when(executor.getDbType()).thenReturn(JdbcConstants.OCEANBASE);

        assertEquals("APP_A.ORDERS:1", executor.buildLockKey(tableRecords));
    }

    @Test
    void undoLogPreservesResolvedSchema() {
        SQLRecognizer recognizer = mock(SQLRecognizer.class);
        when(recognizer.getSQLType()).thenReturn(SQLType.UPDATE);
        when(recognizer.getTableName()).thenReturn("orders");
        TableMeta tableMeta = mock(TableMeta.class);
        when(tableMeta.getOriginalTableName()).thenReturn("APP_A.orders");
        TableRecords beforeImage = mock(TableRecords.class);
        TableRecords afterImage = mock(TableRecords.class);
        when(afterImage.getTableMeta()).thenReturn(tableMeta);
        BaseTransactionalExecutor executor = mock(BaseTransactionalExecutor.class);
        executor.sqlRecognizer = recognizer;
        when(executor.buildUndoItem(beforeImage, afterImage)).thenCallRealMethod();
        when(executor.getDbType()).thenReturn(JdbcConstants.OCEANBASE);

        SQLUndoLog undoLog = executor.buildUndoItem(beforeImage, afterImage);

        assertEquals("APP_A.orders", undoLog.getTableName());
        assertSame(beforeImage, undoLog.getBeforeImage());
        assertSame(afterImage, undoLog.getAfterImage());
    }
}
