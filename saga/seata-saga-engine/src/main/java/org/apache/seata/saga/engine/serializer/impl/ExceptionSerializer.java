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
package org.apache.seata.saga.engine.serializer.impl;

import org.apache.seata.common.exception.ErrorCode;
import org.apache.seata.common.exception.SeataRuntimeException;
import org.apache.seata.saga.engine.serializer.Serializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Exception serializer
 *
 */
public class ExceptionSerializer implements Serializer<Exception, byte[]> {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExceptionSerializer.class);

    private static final Set<String> DEFAULT_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "java.lang.Throwable",
            "java.lang.Exception",
            "java.lang.RuntimeException",
            "java.lang.Error",
            "java.lang.AssertionError",
            "java.lang.IllegalArgumentException",
            "java.lang.IllegalStateException",
            "java.lang.NullPointerException",
            "java.lang.UnsupportedOperationException",
            "java.lang.ArithmeticException",
            "java.lang.IndexOutOfBoundsException",
            "java.lang.ArrayIndexOutOfBoundsException",
            "java.lang.NumberFormatException",
            "java.lang.ClassCastException",
            "java.lang.InterruptedException",
            "java.lang.ReflectiveOperationException",
            "java.lang.reflect.InvocationTargetException",
            "java.io.IOException",
            "java.io.EOFException",
            "java.net.SocketException",
            "java.net.ConnectException",
            "javax.script.ScriptException",
            "java.io.FileNotFoundException",
            "java.util.concurrent.TimeoutException",
            "java.util.concurrent.ExecutionException",
            "java.sql.SQLException",
            "java.sql.SQLTransientException",
            "java.sql.SQLNonTransientException",
            "java.sql.SQLIntegrityConstraintViolationException",
            "java.sql.SQLSyntaxErrorException",
            "java.lang.Enum",
            "java.lang.String",
            "java.lang.StackTraceElement",
            "java.util.ArrayList",
            "java.util.Collections$EmptyList",
            // Java 8 uses this serializable wrapper for the empty suppressed-exception list.
            "java.util.Collections$UnmodifiableCollection",
            "java.util.Collections$UnmodifiableList",
            "org.apache.seata.common.exception.FrameworkException",
            "org.apache.seata.common.exception.FrameworkErrorCode",
            "org.apache.seata.common.exception.SeataRuntimeException",
            "org.apache.seata.saga.engine.exception.EngineExecutionException",
            "org.apache.seata.saga.engine.exception.ForwardInvalidException",
            "org.apache.seata.saga.statelang.validator.ValidationException",
            "io.seata.common.exception.FrameworkException",
            "io.seata.common.exception.FrameworkErrorCode",
            "io.seata.saga.engine.exception.EngineExecutionException",
            "io.seata.saga.engine.exception.ForwardInvalidException")));

    private final Set<String> allowedTypes;

    public ExceptionSerializer() {
        String configured = System.getProperty("seata.saga.additionalExceptionTypes", "");
        if (configured.trim().isEmpty()) {
            allowedTypes = DEFAULT_TYPES;
        } else {
            Set<String> types = new HashSet<>(DEFAULT_TYPES);
            for (String name : configured.split(",")) {
                if (!name.trim().isEmpty()) {
                    types.add(name.trim());
                }
            }
            allowedTypes = Collections.unmodifiableSet(types);
        }
    }

    public ExceptionSerializer(Set<String> additionalTypes) {
        Set<String> types = new HashSet<>(DEFAULT_TYPES);
        types.addAll(additionalTypes);
        allowedTypes = Collections.unmodifiableSet(types);
    }

    static boolean isClassAllowed(String className) {
        return isClassAllowed(className, DEFAULT_TYPES);
    }

    private static boolean isClassAllowed(String name, Set<String> types) {
        if (!name.startsWith("[")) {
            return types.contains(name);
        }
        int i = 0;
        while (i < name.length() && name.charAt(i) == '[') {
            i++;
        }
        if (i == name.length() - 1) {
            return "ZBCSIJFD".indexOf(name.charAt(i)) >= 0;
        }
        return i < name.length()
                && name.charAt(i) == 'L'
                && name.endsWith(";")
                && types.contains(name.substring(i + 1, name.length() - 1));
    }

    public static byte[] serializeByObjectOutput(Object o) {

        return write(o, null);
    }

    private static byte[] write(Object o, Set<String> types) {
        byte[] result = null;
        if (o != null) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(baos) {
                @Override
                protected void annotateClass(Class<?> type) {
                    if (types != null && !isClassAllowed(type.getName(), types)) {
                        throw new SeataRuntimeException(
                                ErrorCode.ERR_DESERIALIZATION_SECURITY,
                                "Unconfigured exception detail type: " + type.getName());
                    }
                }

                @Override
                protected void annotateProxyClass(Class<?> type) {
                    if (types != null) {
                        throw new SeataRuntimeException(
                                ErrorCode.ERR_DESERIALIZATION_SECURITY,
                                "Proxy classes are not supported in persisted exceptions");
                    }
                }
            }) {
                oos.writeObject(o);
                oos.flush();
                result = baos.toByteArray();
            } catch (IOException e) {
                LOGGER.error("serializer failed: {}", o.getClass(), e);
                throw new RuntimeException("IO Create Error", e);
            }
        }
        return result;
    }

    public static <T> T deserializeByObjectInputStream(byte[] bytes, Class<T> valueType) {

        if (bytes == null) {
            return null;
        }

        Object result = deserializeByObjectInputStream(bytes);
        return valueType.cast(result);
    }

    public static Object deserializeByObjectInputStream(byte[] bytes) {

        return read(bytes, DEFAULT_TYPES);
    }

    private static Object read(byte[] bytes, Set<String> types) {
        Object result = null;
        if (bytes != null) {
            ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
            try (ObjectInputStream ois = new ObjectInputStream(bais) {
                @Override
                protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
                    if (!isClassAllowed(desc.getName(), types)) {
                        throw new SeataRuntimeException(
                                ErrorCode.ERR_DESERIALIZATION_SECURITY,
                                "Failed to deserialize object: " + desc.getName() + " is not permitted");
                    }
                    return super.resolveClass(desc);
                }

                @Override
                protected Class<?> resolveProxyClass(String[] interfaces) {
                    throw new SeataRuntimeException(
                            ErrorCode.ERR_DESERIALIZATION_SECURITY,
                            "Proxy classes are not supported in persisted exceptions");
                }
            }) {
                result = ois.readObject();
            } catch (IOException e) {
                LOGGER.error("deserialize failed:", e);
                throw new RuntimeException("IO Create Error", e);
            } catch (ClassNotFoundException e) {
                LOGGER.error("deserialize failed:", e);
                throw new RuntimeException("Cannot find specified class", e);
            }
        }
        return result;
    }

    @Override
    public byte[] serialize(Exception object) {

        return write(object, allowedTypes);
    }

    @Override
    public Exception deserialize(byte[] bytes) {
        return Exception.class.cast(read(bytes, allowedTypes));
    }
}
