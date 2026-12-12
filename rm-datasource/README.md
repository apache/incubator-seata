<!--
    Licensed to the Apache Software Foundation (ASF) under one or more
    contributor license agreements.  See the NOTICE file distributed with
    this work for additional information regarding copyright ownership.
    The ASF licenses this file to You under the Apache License, Version 2.0
    (the "License"); you may not use this file except in compliance with
    the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
-->

# AT undo log value types

Jackson, Fastjson2, Kryo and Fory undo log readers support the Seata before/after image model, built-in SQL value types and common collection representations. The stored format and Kryo registration order are unchanged.

For driver-specific value classes, set the JVM property on every RM that can roll back the record. Example:

```text
-Dseata.undo.additionalAllowedTypes=com.example.jdbc.Money,com.example.jdbc.CurrencyCode
```

The default additional set is empty. Supply exact binary class names, including nested value types used by the driver. The set is read once per JVM. Add the configuration before upgrading readers or persisting values from a new driver, restart participating RMs, and verify a rollback with representative existing records. Explicit Jackson deserializers and Kryo registrations continue to apply to their respective codecs.
