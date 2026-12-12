# Reading persisted Saga exceptions

The default exception serializer reads standard exception graphs and Seata engine exceptions, including causes, stack traces and suppressed exceptions. It uses the existing Java serialization format. Deployments that persist application-specific exception types or custom detail fields should configure their exact binary class names before upgrading. Include serializable superclass descriptors used by those types. Dynamic proxies are unsupported.

Configure the serializer on the state log store in the Saga application. For example, when constructing the store in a Spring configuration:

```java
Set<String> additionalTypes = new HashSet<>(Arrays.asList(
        "com.example.orders.OrderException",
        "com.example.orders.OrderErrorCode"));
stateLogStore.setExceptionSerializer(new ExceptionSerializer(additionalTypes));
```

Both instance methods check class descriptors. An unconfigured detail type fails at write time. Some JDK and Spring exceptions also need explicit entries. For example, a socket timeout includes both `java.net.SocketTimeoutException` and `java.io.InterruptedIOException`. The static read helpers always use the default type set.

The additional set is empty by default and applies to that serializer instance. Install the same configuration on each application instance that reads the database. Check persisted exception samples before a rolling upgrade. For a different storage format, the store also accepts a custom `Serializer<Exception, byte[]>`.
