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

# Reading persisted Saga exceptions

The default exception serializer reads standard exception graphs and Seata engine exceptions, including causes, stack traces and suppressed exceptions. It uses the existing Java serialization format. Deployments that persist application-specific exception types or custom detail fields should configure their exact binary class names before upgrading. Include serializable superclass descriptors used by those types. Dynamic proxies are unsupported.

For the default database store, set the following JVM option on each Saga application before upgrading the binary. Older versions ignore the option. New default serializer instances read this comma-separated list of exact binary names. The default is empty.

```text
-Dseata.saga.additionalExceptionTypes=com.example.orders.OrderException,com.example.orders.OrderErrorCode
```

To configure an individual store, supply its own explicit set in the application configuration. This constructor uses the supplied additions independently of the JVM setting:

```java
Set<String> additionalTypes = new HashSet<>(Arrays.asList(
        "com.example.orders.OrderException",
        "com.example.orders.OrderErrorCode"));
stateLogStore.setExceptionSerializer(new ExceptionSerializer(additionalTypes));
```

Both instance methods check class descriptors. An unconfigured detail type fails at write time. Some JDK and Spring exceptions also need explicit entries. For example, a socket timeout includes both `java.net.SocketTimeoutException` and `java.io.InterruptedIOException`. The static read helpers always use the default type set.

The additional set is empty by default and applies to that serializer instance. Install the same configuration on each application instance that reads the database. Check persisted exception samples before a rolling upgrade. For a different storage format, the store also accepts a custom `Serializer<Exception, byte[]>`.
