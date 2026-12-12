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
package org.apache.seata.rm.datasource.undo.parser;

import org.apache.seata.common.executor.Initialize;
import org.apache.seata.rm.datasource.sql.struct.Field;
import org.apache.seata.rm.datasource.sql.struct.Row;
import org.apache.seata.rm.datasource.sql.struct.TableRecords;
import org.apache.seata.rm.datasource.undo.BranchUndoLog;
import org.apache.seata.rm.datasource.undo.SQLUndoLog;
import org.apache.seata.rm.datasource.undo.UndoLogParser;
import org.apache.seata.sqlparser.SQLType;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class UndoLogValueTypesTest {
    @Test
    void unknownDriverValueIsRejectedBeforePersistence() {
        for (UndoLogParser parser : Arrays.asList(
                new JacksonUndoLogParser(),
                new Fastjson2UndoLogParser(),
                new KryoUndoLogParser(),
                new ForyUndoLogParser())) {
            ((Initialize) parser).init();
            BranchUndoLog log = logWithValue(new DriverValue());
            assertThrows(RuntimeException.class, () -> parser.encode(log), parser.getName());
        }
    }

    @Test
    void recognizeArrayComponentsAndHistoricalNames() {
        assertTrue(UndoLogValueTypes.allows("[[I"));
        assertTrue(UndoLogValueTypes.allows("[[Ljava.lang.String;"));
        assertTrue(UndoLogValueTypes.allows("io.seata.rm.datasource.undo.BranchUndoLog"));
        assertFalse(UndoLogValueTypes.allows("[Lcom.example.Unconfigured;"));
        assertTrue(UndoLogValueTypes.allows("[Lcom.example.Driver;", Collections.singleton("com.example.Driver")));
    }

    private static BranchUndoLog logWithValue(Object value) {
        Row row = new Row();
        row.add(new Field("balance", Types.JAVA_OBJECT, value));
        TableRecords before = new TableRecords();
        before.setRows(new ArrayList<>(Collections.singletonList(row)));
        SQLUndoLog sql = new SQLUndoLog();
        sql.setSqlType(SQLType.UPDATE);
        sql.setBeforeImage(before);
        BranchUndoLog log = new BranchUndoLog();
        log.setSqlUndoLogs(new ArrayList<>(Collections.singletonList(sql)));
        return log;
    }

    public static class DriverValue {
        public int amount = 12;
    }
}
