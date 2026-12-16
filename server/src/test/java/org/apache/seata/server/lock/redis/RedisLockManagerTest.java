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
package org.apache.seata.server.lock.redis;

import org.apache.seata.common.exception.StoreException;
import org.apache.seata.core.exception.TransactionException;
import org.apache.seata.core.lock.Locker;
import org.apache.seata.core.model.LockStatus;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.ServerRunner;
import org.apache.seata.server.lock.LockManager;
import org.apache.seata.server.session.BranchSession;
import org.apache.seata.server.storage.redis.JedisPooledFactory;
import org.apache.seata.server.storage.redis.lock.RedisLockManager;
import org.apache.seata.server.storage.redis.lock.RedisLocker;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import redis.clients.jedis.Jedis;

import java.io.IOException;

@EnabledIfSystemProperty(named = "redisCaseEnabled", matches = "true")
@MockitoBean(types = ServerRunner.class)
public class RedisLockManagerTest extends BaseSpringBootTest {
    static LockManager lockManager = null;

    static Jedis jedis = null;

    /**
     * because of mock redis server can not run lua script,
     * if you want to test lua mode, please modify application.yaml and config your redis instance info.
     *
     * @param context
     * @throws IOException
     */
    @BeforeAll
    public static void start(ApplicationContext context) throws IOException {
        try (Jedis ignored = JedisPooledFactory.getJedisInstance()) {
            lockManager = new RedisLockManagerForTest();
        }
    }

    @Test
    public void acquireLock() throws TransactionException {
        BranchSession branchSession = getBranchSession();
        try {
            Assertions.assertTrue(lockManager.acquireLock(branchSession));
        } finally {
            Assertions.assertTrue(lockManager.releaseLock(branchSession));
        }
    }

    /**
     * test in lua mode, a global lock is found in the Rollbacking state, fast failure
     */
    @Test
    public void acquireLockByLuaFastFailure() throws TransactionException {
        BranchSession branchLockSession = getBranchSession();
        Assertions.assertTrue(lockManager.acquireLock(branchLockSession));
        try {
            lockManager.updateLockStatus(branchLockSession.getXid(), LockStatus.Rollbacking);

            BranchSession branchSession = getBranchSession();
            Assertions.assertThrows(StoreException.class, () -> {
                lockManager.acquireLock(branchSession, false, false);
            });
        } finally {
            Assertions.assertTrue(lockManager.releaseLock(branchLockSession));
        }
    }

    /**
     * test in lua mode, other hold the lock
     */
    @Test
    public void acquireLockByLuaHolding() throws TransactionException {
        BranchSession branchLockSession = getBranchSession();
        Assertions.assertTrue(lockManager.acquireLock(branchLockSession));
        try {
            BranchSession branchSession = getBranchSession();
            branchSession.setXid(getClass().getSimpleName() + ":786754");

            Assertions.assertFalse(lockManager.acquireLock(branchSession));
        } finally {
            Assertions.assertTrue(lockManager.releaseLock(branchLockSession));
        }
    }

    @Test
    public void unLock() throws TransactionException {
        BranchSession branchSession = getBranchSession();
        Assertions.assertTrue(lockManager.releaseLock(branchSession));
    }

    @Test
    public void isLockable() throws TransactionException {
        BranchSession branchSession = new BranchSession();
        branchSession.setXid(getClass().getSimpleName() + ":56877898");
        branchSession.setTransactionId(245686786);
        branchSession.setBranchId(467568);
        branchSession.setResourceId(getClass().getSimpleName());
        branchSession.setLockKey("t1:8,7;t2:1,2");
        Assertions.assertTrue(lockManager.acquireLock(branchSession));
        try {
            BranchSession branchSession2 = new BranchSession();
            branchSession2.setXid(getClass().getSimpleName() + ":56877898");
            branchSession2.setTransactionId(245686786);
            branchSession2.setBranchId(1242354576);
            branchSession2.setResourceId(getClass().getSimpleName());
            branchSession2.setLockKey("t1:8");
            Assertions.assertTrue(lockManager.isLockable(
                    branchSession2.getXid(), branchSession2.getResourceId(), branchSession2.getLockKey()));
        } finally {
            Assertions.assertTrue(lockManager.releaseLock(branchSession));
        }
    }

    @Test
    public void updateLockStatus() throws TransactionException {
        BranchSession branchSession = getBranchSession();
        Assertions.assertTrue(lockManager.acquireLock(branchSession));
        try {
            lockManager.updateLockStatus(branchSession.getXid(), LockStatus.Rollbacking);
        } finally {
            Assertions.assertTrue(lockManager.releaseLock(branchSession));
        }
    }

    public static class RedisLockManagerForTest extends RedisLockManager {

        public RedisLockManagerForTest() {}

        @Override
        public Locker getLocker(BranchSession branchSession) {
            return new RedisLocker();
        }
    }

    private BranchSession getBranchSession() {
        BranchSession branchSession = new BranchSession();
        branchSession.setXid(getClass().getSimpleName() + ":786756");
        branchSession.setTransactionId(123543465);
        branchSession.setBranchId(5756678);
        branchSession.setResourceId(getClass().getSimpleName());
        branchSession.setLockKey("t1:13,14;t2:11,12");
        return branchSession;
    }
}
