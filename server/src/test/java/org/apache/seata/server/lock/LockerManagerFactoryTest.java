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

import org.apache.seata.common.ConfigurationKeys;
import org.apache.seata.common.Constants;
import org.apache.seata.common.exception.StoreException;
import org.apache.seata.common.holder.ObjectHolder;
import org.apache.seata.common.loader.EnhancedServiceNotFoundException;
import org.apache.seata.common.store.LockMode;
import org.apache.seata.config.ConfigurationCache;
import org.apache.seata.core.lock.Locker;
import org.apache.seata.core.model.LockStatus;
import org.apache.seata.server.session.BranchSession;
import org.apache.seata.server.storage.db.lock.DataBaseLockManager;
import org.apache.seata.server.storage.file.lock.FileLockManager;
import org.apache.seata.server.storage.file.spi.FileLockStore;
import org.apache.seata.server.storage.raft.lock.RaftLockManager;
import org.apache.seata.server.storage.redis.lock.RedisLockManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.lang.reflect.Field;
import java.util.Map;

import static org.mockito.Mockito.mock;

class LockerManagerFactoryTest {

    private Object originalEnvironment;

    @BeforeEach
    void beforeEach() {
        originalEnvironment = ObjectHolder.INSTANCE.getObject(Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT);
        ObjectHolder.INSTANCE.setObject(Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT, new MockEnvironment());
        clearConfig();
    }

    @AfterEach
    void afterEach() throws Exception {
        clearConfig();
        restoreEnvironment();
    }

    @Test
    void testFacadeRoutesOperationsToCurrentManagerAfterReplacement() throws Exception {
        LockManager first = mock(LockManager.class);
        LockManager next = mock(LockManager.class);
        BranchSession branch = new BranchSession();
        org.apache.seata.server.session.GlobalSession global =
                mock(org.apache.seata.server.session.GlobalSession.class);
        lockManagerField().set(null, first);
        LockManager facade = new DelegatingLockManager();
        Mockito.when(first.acquireLock(branch)).thenReturn(true);
        Assertions.assertTrue(facade.acquireLock(branch));
        lockManagerField().set(null, next);
        Mockito.when(next.acquireLock(branch, true, false)).thenReturn(true);
        Mockito.when(next.releaseLock(branch)).thenReturn(true);
        Mockito.when(next.releaseGlobalSessionLock(global)).thenReturn(true);
        Mockito.when(next.isLockable("x", "r", "t:1")).thenReturn(true);
        Assertions.assertTrue(facade.acquireLock(branch, true, false));
        Assertions.assertTrue(facade.releaseLock(branch));
        Assertions.assertTrue(facade.releaseGlobalSessionLock(global));
        Assertions.assertTrue(facade.isLockable("x", "r", "t:1"));
        facade.collectRowLocks(branch);
        facade.updateLockStatus("x", LockStatus.Rollbacking);
        Mockito.verify(next).collectRowLocks(branch);
        Mockito.verify(next).updateLockStatus("x", LockStatus.Rollbacking);
        Mockito.verify(first).acquireLock(branch);
        Mockito.verifyNoMoreInteractions(first);
    }

    @Test
    void testUntypedFileModeAccessPreservesLegacyConstructor() throws Exception {
        Assertions.assertInstanceOf(FileLockManager.class, LockerManagerFactory.getLockManager());
        Assertions.assertNotNull(new FileLockManager());
        Assertions.assertEquals(
                void.class, LockerManagerFactory.class.getMethod("init").getReturnType());
        Assertions.assertEquals(
                void.class,
                LockerManagerFactory.class.getMethod("init", LockMode.class).getReturnType());
    }

    @Test
    void testTypedInitInjectsExactFileLockStore() throws Exception {
        FileLockStore lockStore = mock(FileLockStore.class);
        Locker locker = mock(Locker.class);
        BranchSession branchSession = new BranchSession();
        org.mockito.Mockito.when(lockStore.getLocker(branchSession)).thenReturn(locker);

        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {lockStore});

        FileLockManager lockManager = (FileLockManager) LockerManagerFactory.getLockManager();
        Assertions.assertSame(locker, lockManager.getLocker(branchSession));
        lockManager.releaseLock(branchSession);
        org.mockito.Mockito.verify(lockStore).releaseBranchLock(branchSession);
    }

    @Test
    void testManagerWideOperationsUseLockerWithoutBranchSession() throws Exception {
        FileLockStore lockStore = Mockito.mock(FileLockStore.class);
        Locker locker = Mockito.mock(Locker.class);
        Mockito.when(lockStore.getLocker(null)).thenReturn(locker);
        Mockito.when(locker.isLockable(Mockito.anyList())).thenReturn(true, false);
        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {lockStore});
        FileLockManager lockManager = (FileLockManager) LockerManagerFactory.getLockManager();
        String xid = "127.0.0.1:8091:4001";
        String resourceId = "jdbc:mysql://127.0.0.1/db";

        Assertions.assertTrue(lockManager.isLockable(xid, resourceId, "t_order:4"));
        Assertions.assertFalse(lockManager.isLockable(xid, resourceId, "t_order:4"));
        lockManager.updateLockStatus(xid, LockStatus.Rollbacking);
        lockManager.cleanAllLocks();

        Mockito.verify(lockStore, Mockito.times(4)).getLocker(null);
        Mockito.verify(locker, Mockito.times(2))
                .isLockable(Mockito.argThat(locks -> locks.size() == 1
                        && xid.equals(locks.get(0).getXid())
                        && resourceId.equals(locks.get(0).getResourceId())
                        && "t_order".equals(locks.get(0).getTableName())
                        && "4".equals(locks.get(0).getPk())));
        Mockito.verify(locker).updateLockStatus(xid, LockStatus.Rollbacking);
        Mockito.verify(locker).cleanAllLocks();
        Mockito.verifyNoMoreInteractions(lockStore, locker);
    }

    @Test
    void testUntypedInitIsNoopAfterTypedFileModeInstallation() {
        FileLockStore lockStore = mock(FileLockStore.class);
        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {lockStore});
        LockManager installed = LockerManagerFactory.getLockManager();

        LockerManagerFactory.init();

        Assertions.assertSame(installed, LockerManagerFactory.getLockManager());
    }

    @Test
    void testTypedReinstallUsesNewStoreRatherThanCachedFacade() throws Exception {
        FileLockStore first = mock(FileLockStore.class);
        FileLockStore second = mock(FileLockStore.class);
        Locker expected = mock(Locker.class);
        Mockito.when(second.getLocker(null)).thenReturn(expected);
        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {first});
        LockManager previous = LockerManagerFactory.getLockManager();
        LockerManagerFactory.destroy();
        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {second});
        FileLockManager current = (FileLockManager) LockerManagerFactory.getLockManager();
        Assertions.assertNotSame(previous, current);
        Assertions.assertSame(expected, current.getLocker(null));
        Mockito.verifyNoInteractions(first);
    }

    @Test
    void testTypedFileModeInitRejectsExistingManager() throws Exception {
        FileLockStore originalStore = mock(FileLockStore.class);
        FileLockStore replacementStore = mock(FileLockStore.class);
        LockerManagerFactory.init(LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {originalStore});
        LockManager installed = LockerManagerFactory.getLockManager();

        StoreException thrown = Assertions.assertThrows(
                StoreException.class,
                () -> LockerManagerFactory.init(
                        LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {replacementStore}));

        Assertions.assertTrue(thrown.getMessage().contains("already installed"));
        Assertions.assertSame(installed, lockManagerField().get(null));
    }

    @Test
    void testExplicitDbRedisAndRaftModesRemainLoaderBacked() {
        Assertions.assertTrue(LockerManagerFactory.install(LockMode.DB));
        Assertions.assertFalse(LockerManagerFactory.install(LockMode.DB));
        Assertions.assertInstanceOf(DataBaseLockManager.class, LockerManagerFactory.getLockManager());
        LockerManagerFactory.destroy();
        LockerManagerFactory.init(LockMode.REDIS);
        Assertions.assertInstanceOf(RedisLockManager.class, LockerManagerFactory.getLockManager());
        LockerManagerFactory.destroy();
        LockerManagerFactory.init(LockMode.RAFT);
        Assertions.assertInstanceOf(RaftLockManager.class, LockerManagerFactory.getLockManager());
    }

    @Test
    void testTypedInitDoesNotPublishManagerForUnknownConstructor() throws Exception {
        Assertions.assertThrows(
                EnhancedServiceNotFoundException.class,
                () -> LockerManagerFactory.init(
                        LockMode.FILE, new Class<?>[] {String.class}, new Object[] {"not-a-store"}));
        Assertions.assertNull(lockManagerField().get(null));
    }

    @Test
    void testTypedInitRejectsNullArgumentTypesWithoutPublication() throws Exception {
        assertTypedInitRejected(null, new Object[] {mock(FileLockStore.class)});
    }

    @Test
    void testTypedInitRejectsNullArgumentsWithoutPublication() throws Exception {
        assertTypedInitRejected(new Class<?>[] {FileLockStore.class}, null);
    }

    @Test
    void testTypedInitRejectsUnequalArgumentMetadataWithoutPublication() throws Exception {
        assertTypedInitRejected(new Class<?>[] {FileLockStore.class}, new Object[0]);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("runtimeProviders")
    void testRuntimeStoreBindingContract(Class<? extends FileLockManager> provider, boolean cached) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("legacy-singleton");
        java.nio.file.Path service = dir.resolve("META-INF/services/" + LockManager.class.getName());
        java.nio.file.Files.createDirectories(service.getParent());
        java.nio.file.Files.write(service, provider.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.apache.seata.common.loader.EnhancedServiceLoader.unload(LockManager.class);
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[] {dir.toUri().toURL()}, getClass().getClassLoader())) {
            LockManager original = null;
            if (cached) {
                original = org.apache.seata.common.loader.EnhancedServiceLoader.load(LockManager.class, "file", loader);
            } else {
                // Load definitions without constructing a singleton with its no-argument constructor.
                Assertions.assertThrows(
                        RuntimeException.class,
                        () -> org.apache.seata.common.loader.EnhancedServiceLoader.load(
                                LockManager.class, "missing", loader));
            }
            FileLockStore store = mock(FileLockStore.class);
            if (provider == TypedPrototype.class) {
                Assertions.assertTrue(LockerManagerFactory.init(
                        LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {store}));
                Assertions.assertSame(
                        store, ((FileLockManager) LockerManagerFactory.getLockManager()).getFileLockStore());
            } else {
                StoreException failure = Assertions.assertThrows(
                        StoreException.class,
                        () -> LockerManagerFactory.init(
                                LockMode.FILE, new Class<?>[] {FileLockStore.class}, new Object[] {store}));
                Assertions.assertTrue(failure.getMessage().contains("prototype"));
                Assertions.assertNull(lockManagerField().get(null));
                LockerManagerFactory.init(LockMode.FILE);
                FileLockManager fallback = Assertions.assertInstanceOf(provider, LockerManagerFactory.getLockManager());
                Assertions.assertNotSame(store, fallback.getFileLockStore());
                if (cached && provider != WrongPrototype.class) {
                    Assertions.assertSame(original, fallback);
                }
            }
        } finally {
            LockerManagerFactory.destroy();
            org.apache.seata.common.loader.EnhancedServiceLoader.unload(LockManager.class);
            java.nio.file.Files.delete(service);
            java.nio.file.Files.delete(service.getParent());
            java.nio.file.Files.delete(service.getParent().getParent());
            java.nio.file.Files.delete(dir);
        }
    }

    @org.apache.seata.common.loader.LoadLevel(name = "file", order = 100)
    public static class LegacySingleton extends FileLockManager {
        public LegacySingleton() {}
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> runtimeProviders() {
        return java.util.stream.Stream.of(
                        LegacySingleton.class, TypedSingleton.class, WrongPrototype.class, TypedPrototype.class)
                .flatMap(provider -> java.util.stream.Stream.of(
                        org.junit.jupiter.params.provider.Arguments.of(provider, false),
                        org.junit.jupiter.params.provider.Arguments.of(provider, true)));
    }

    @org.apache.seata.common.loader.LoadLevel(name = "file", order = 100)
    public static class TypedSingleton extends FileLockManager {
        public TypedSingleton() {}

        public TypedSingleton(FileLockStore store) {
            super(store);
        }
    }

    @org.apache.seata.common.loader.LoadLevel(
            name = "file",
            order = 100,
            scope = org.apache.seata.common.loader.Scope.PROTOTYPE)
    public static class WrongPrototype extends FileLockManager {
        public WrongPrototype() {}

        public WrongPrototype(FileLockStore ignored) {
            super();
        }
    }

    @org.apache.seata.common.loader.LoadLevel(
            name = "file",
            order = 100,
            scope = org.apache.seata.common.loader.Scope.PROTOTYPE)
    public static class TypedPrototype extends FileLockManager {
        public TypedPrototype() {}

        public TypedPrototype(FileLockStore store) {
            super(store);
        }
    }

    private static void assertTypedInitRejected(Class<?>[] argumentTypes, Object[] arguments) throws Exception {
        Field field = lockManagerField();
        Assertions.assertAll(
                () -> Assertions.assertThrows(
                        IllegalArgumentException.class,
                        () -> LockerManagerFactory.init(LockMode.FILE, argumentTypes, arguments)),
                () -> Assertions.assertNull(field.get(null)));
    }

    private static Field lockManagerField() throws NoSuchFieldException {
        Field field = LockerManagerFactory.class.getDeclaredField("LOCK_MANAGER");
        field.setAccessible(true);
        return field;
    }

    private void clearConfig() {
        LockerManagerFactory.destroy();
        System.clearProperty(ConfigurationKeys.STORE_LOCK_MODE);
        System.clearProperty(ConfigurationKeys.STORE_FILE_ENGINE);
        ConfigurationCache.clear();
    }

    @SuppressWarnings("unchecked")
    private void restoreEnvironment() throws Exception {
        Field field = ObjectHolder.class.getDeclaredField("OBJECT_MAP");
        field.setAccessible(true);
        Map<String, Object> objectMap = (Map<String, Object>) field.get(ObjectHolder.INSTANCE);
        if (originalEnvironment == null) {
            objectMap.remove(Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT);
        } else {
            objectMap.put(Constants.OBJECT_KEY_SPRING_CONFIGURABLE_ENVIRONMENT, originalEnvironment);
        }
    }
}
