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
package org.apache.seata.server.lock;

import org.apache.seata.common.exception.StoreException;
import org.apache.seata.common.loader.EnhancedServiceLoader;
import org.apache.seata.common.loader.LoadLevel;
import org.apache.seata.common.loader.Scope;
import org.apache.seata.common.store.LockMode;
import org.apache.seata.server.storage.file.spi.FileLockStore;
import org.apache.seata.server.storage.file.spi.FileLockStoreAware;
import org.apache.seata.server.store.StoreConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The type Lock manager factory.
 *
 */
public class LockerManagerFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(LockerManagerFactory.class);

    /**
     * the lock manager
     */
    private static volatile LockManager LOCK_MANAGER;

    /**
     * Get lock manager.
     *
     * @return the lock manager
     */
    public static LockManager getLockManager() {
        init();
        return LOCK_MANAGER;
    }

    public static void init() {
        init(null);
    }

    public static void destroy() {
        LOCK_MANAGER = null;
    }

    public static void init(LockMode lockMode) {
        install(lockMode);
    }

    /** Installs a legacy manager and reports whether this call owns the installation. */
    public static boolean install(LockMode lockMode) {
        if (LOCK_MANAGER != null) {
            return false;
        }
        synchronized (LockerManagerFactory.class) {
            if (LOCK_MANAGER != null) {
                return false;
            }
            if (null == lockMode) {
                lockMode = StoreConfig.getLockMode();
            }
            LOGGER.info("use lock store mode: {}", lockMode.getName());
            LOCK_MANAGER = EnhancedServiceLoader.load(LockManager.class, lockMode.getName());
            return true;
        }
    }

    public static boolean init(LockMode lockMode, Class<?>[] argumentTypes, Object[] arguments) {
        if (argumentTypes == null || arguments == null) {
            throw new IllegalArgumentException("argumentTypes and arguments must not be null");
        }
        if (argumentTypes.length != arguments.length) {
            throw new IllegalArgumentException("argumentTypes and arguments must have the same length");
        }
        LockMode resolvedLockMode = lockMode == null ? StoreConfig.getLockMode() : lockMode;
        if (LOCK_MANAGER != null) {
            rejectExistingTypedFileManager(resolvedLockMode);
            return false;
        }
        synchronized (LockerManagerFactory.class) {
            if (LOCK_MANAGER != null) {
                rejectExistingTypedFileManager(resolvedLockMode);
                return false;
            }
            LOGGER.info("use lock store mode: {}", resolvedLockMode.getName());
            boolean runtimeBinding = resolvedLockMode == LockMode.FILE
                    && argumentTypes.length == 1
                    && argumentTypes[0] == FileLockStore.class;
            LockManager candidate;
            try {
                candidate = EnhancedServiceLoader.load(
                        LockManager.class, resolvedLockMode.getName(), argumentTypes, arguments);
            } catch (RuntimeException failure) {
                if (runtimeBinding) {
                    throw new StoreException(
                            failure,
                            "Non-default FILE engines require a prototype LockManager with "
                                    + "a FileLockStore constructor and FileLockStoreAware binding; legacy providers remain "
                                    + "supported by store.file.engine=default");
                }
                throw failure;
            }
            if (runtimeBinding) {
                LoadLevel level = candidate.getClass().getAnnotation(LoadLevel.class);
                if (level == null
                        || level.scope() != Scope.PROTOTYPE
                        || !(candidate instanceof FileLockStoreAware)
                        || ((FileLockStoreAware) candidate).getFileLockStore() != arguments[0]) {
                    throw new StoreException(
                            "Cannot install " + candidate.getClass().getName()
                                    + ": non-default FILE engines require a prototype FileLockStoreAware manager bound "
                                    + "to the supplied store; cached singleton providers cannot be reused");
                }
            }
            LOCK_MANAGER = candidate;
            return true;
        }
    }

    private static void rejectExistingTypedFileManager(LockMode lockMode) {
        if (LockMode.FILE == lockMode) {
            throw new StoreException(
                    "FileMode lock manager is already installed; refusing to replace its FileLockStore binding");
        }
    }
}
