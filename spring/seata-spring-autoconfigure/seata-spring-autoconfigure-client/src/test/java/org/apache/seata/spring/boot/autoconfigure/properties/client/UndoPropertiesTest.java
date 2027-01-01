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
package org.apache.seata.spring.boot.autoconfigure.properties.client;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class UndoPropertiesTest {

    @Test
    public void testUndoProperties() {
        UndoProperties undoProperties = new UndoProperties();
        undoProperties.setDataValidation(true);
        Assertions.assertTrue(undoProperties.isDataValidation());

        undoProperties.setLogSerialization("jackson");
        Assertions.assertEquals("jackson", undoProperties.getLogSerialization());

        undoProperties.setLogTable("table");
        Assertions.assertEquals("table", undoProperties.getLogTable());

        undoProperties.setOnlyCareUpdateColumns(true);
        Assertions.assertTrue(undoProperties.isOnlyCareUpdateColumns());

        Assertions.assertTrue(undoProperties.isMysqlLegacyCompatibility());
        undoProperties.setMysqlLegacyCompatibility(false);
        Assertions.assertFalse(undoProperties.isMysqlLegacyCompatibility());
    }
}
