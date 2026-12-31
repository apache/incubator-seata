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
package org.apache.seata.server.storage.redis.store;

import com.google.common.collect.ImmutableMap;
import org.apache.seata.common.exception.RedisException;
import org.apache.seata.common.util.BeanUtils;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.store.BranchTransactionDO;
import org.apache.seata.core.store.GlobalTransactionDO;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.ServerRunner;
import org.apache.seata.server.console.entity.param.GlobalSessionParam;
import org.apache.seata.server.session.GlobalSession;
import org.apache.seata.server.session.SessionCondition;
import org.apache.seata.server.session.SessionHolder;
import org.apache.seata.server.session.SessionManager;
import org.apache.seata.server.storage.redis.JedisPooledFactory;
import org.apache.seata.server.store.TransactionStoreManager.LogOperation;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisDataException;

import java.util.*;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@MockitoBean(types = ServerRunner.class)
class RedisTransactionStoreUnitTest extends BaseSpringBootTest {
    private Jedis jedis;
    private Pipeline pipeline;
    private Transaction transaction;
    private MockedStatic<JedisPooledFactory> factory;
    private RedisTransactionStoreManager store;
    private ImmutableMap<LogOperation, Function<GlobalTransactionDO, Boolean>> previousGlobalOperations;
    private ImmutableMap<LogOperation, Function<BranchTransactionDO, Boolean>> previousBranchOperations;

    @BeforeEach
    void open() {
        previousGlobalOperations = RedisTransactionStoreManager.globalMap;
        previousBranchOperations = RedisTransactionStoreManager.branchMap;
        jedis = mock(Jedis.class);
        pipeline = mock(Pipeline.class);
        transaction = mock(Transaction.class);
        factory = mockStatic(JedisPooledFactory.class);
        factory.when(JedisPooledFactory::getJedisInstance).thenReturn(jedis);
        when(jedis.pipelined()).thenReturn(pipeline);
        when(jedis.multi()).thenReturn(transaction);
        // The shared maps can hold method references bound to a Lua store.
        RedisTransactionStoreManager.globalMap = null;
        RedisTransactionStoreManager.branchMap = null;
        store = new RedisTransactionStoreManager();
    }

    @AfterEach
    void close() {
        RedisTransactionStoreManager.globalMap = previousGlobalOperations;
        RedisTransactionStoreManager.branchMap = previousBranchOperations;
        if (factory != null) {
            factory.close();
        }
    }

    private GlobalTransactionDO global() {
        GlobalTransactionDO g = new GlobalTransactionDO();
        g.setXid("127.0.0.1:8091:42");
        g.setTransactionId(42L);
        g.setStatus(GlobalStatus.Begin.getCode());
        g.setBeginTime(100L);
        g.setTimeout(2000);
        g.setApplicationId("app");
        g.setTransactionServiceGroup("group");
        g.setTransactionName("order");
        return g;
    }

    private BranchTransactionDO branch() {
        BranchTransactionDO b = new BranchTransactionDO();
        b.setXid(global().getXid());
        b.setTransactionId(42L);
        b.setBranchId(7L);
        b.setBranchType("AT");
        b.setStatus(1);
        b.setResourceId("db");
        b.setClientId("client");
        return b;
    }

    @Test
    void insertIndexesAndTimestamps() {
        GlobalTransactionDO g = global();
        BranchTransactionDO b = branch();
        assertTrue(store.insertGlobalTransactionDO(g));
        assertTrue(store.insertBranchTransactionDO(b));
        verify(pipeline).zadd("SEATA_BEGIN_TRANSACTIONS", 2100D, "SEATA_GLOBAL_42");
        verify(pipeline).rpush("SEATA_STATUS_1", g.getXid());
        verify(pipeline).rpush("SEATA_BRANCHES_" + g.getXid(), "SEATA_BRANCH_7");
        verify(pipeline).hmset(eq("SEATA_BRANCH_7"), argThat(m -> "7".equals(m.get("branchId"))));
        assertEquals(g.getGmtCreate(), g.getGmtModified());
        assertNotNull(b.getGmtCreate());
        verify(pipeline, times(2)).sync();
        verify(jedis, times(2)).close();
    }

    @Test
    void deleteIsIdempotentAndRemovesIndexes() {
        assertTrue(store.deleteGlobalTransactionDO(global()));
        assertTrue(store.deleteBranchTransactionDO(branch()));
        verify(jedis, never()).pipelined();
        when(jedis.hget(anyString(), eq("xid"))).thenReturn(global().getXid());
        assertTrue(store.deleteGlobalTransactionDO(global()));
        assertTrue(store.deleteBranchTransactionDO(branch()));
        verify(pipeline).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_42");
        verify(pipeline).del("SEATA_GLOBAL_42");
        verify(pipeline).del("SEATA_BRANCH_7");
        verify(pipeline).lrem("SEATA_BRANCHES_" + global().getXid(), 0, "SEATA_BRANCH_7");
    }

    @Test
    void branchUpdateRejectsMissingAndPreservesBlankApplicationData() {
        BranchTransactionDO b = branch();
        assertThrows(RedisException.class, () -> store.updateBranchTransactionDO(b));
        when(jedis.hget("SEATA_BRANCH_7", "status")).thenReturn("1");
        assertTrue(store.updateBranchTransactionDO(b));
        verify(jedis)
                .hmset(
                        eq("SEATA_BRANCH_7"),
                        argThat(m -> !m.containsKey("applicationData") && "1".equals(m.get("status"))));
        b.setApplicationData("payload");
        assertTrue(store.updateBranchTransactionDO(b));
        verify(jedis).hmset(eq("SEATA_BRANCH_7"), argThat(m -> "payload".equals(m.get("applicationData"))));
    }

    @Test
    void globalUpdateHandlesMissingUnchangedInvalidAndConcurrentChanges() {
        GlobalTransactionDO g = global();
        when(jedis.hmget(anyString(), any(String[].class))).thenReturn(Arrays.asList(null, null));
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(g));
        when(jedis.hmget(anyString(), any(String[].class))).thenReturn(Arrays.asList("1", "100"));
        assertTrue(store.updateGlobalTransactionDO(g));
        verify(jedis, times(2)).unwatch();
        verify(jedis, never()).multi();
        g.setStatus(GlobalStatus.Committing.getCode());
        when(transaction.exec()).thenReturn(Collections.emptyList());
        assertTrue(store.updateGlobalTransactionDO(g));
        when(transaction.exec()).thenReturn(Arrays.asList("OK", 1L, 1L, 1L));
        assertTrue(store.updateGlobalTransactionDO(g));
        verify(transaction, times(2)).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_42");
        when(jedis.hmget(anyString(), any(String[].class)))
                .thenReturn(Arrays.asList(String.valueOf(GlobalStatus.Rollbacking.getCode()), "100"));
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(g));
    }

    @Test
    void failedStatusIndexUpdateCompensatesSuccessfulOperations() {
        GlobalTransactionDO g = global();
        g.setStatus(GlobalStatus.Committing.getCode());
        when(jedis.hmget(anyString(), any(String[].class))).thenReturn(Arrays.asList("1", "100"));
        when(jedis.hget("SEATA_GLOBAL_42", "xid")).thenReturn(g.getXid());
        when(transaction.exec()).thenReturn(Arrays.asList("OK", 0L, 1L));
        assertFalse(store.updateGlobalTransactionDO(g));
        verify(transaction).hmset(eq("SEATA_GLOBAL_42"), eq(new HashMap<String, String>() {
            {
                put("status", "1");
                put("gmtModified", "100");
            }
        }));
        verify(jedis).lrem("SEATA_STATUS_2", 0, g.getXid());
        when(transaction.exec()).thenReturn(Arrays.asList("ERR", 1L, 0L));
        assertFalse(store.updateGlobalTransactionDO(g));
        verify(jedis).rpush("SEATA_STATUS_1", g.getXid());
    }

    @Test
    void connectionFailuresAreWrappedForEveryWrite() {
        factory.when(JedisPooledFactory::getJedisInstance).thenThrow(new IllegalStateException("offline"));
        assertThrows(RedisException.class, () -> store.insertGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.insertBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.deleteBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.updateBranchTransactionDO(branch()));
    }

    @Test
    void readsReconstructSessionsAndHandleMissingRecords() {
        String xid = global().getXid();
        assertNull(store.readSession(xid));
        assertTrue(store.readSession(new SessionCondition(xid)).isEmpty());
        SessionCondition condition = new SessionCondition();
        condition.setTransactionId(42L);
        assertTrue(store.readSession(condition).isEmpty());
        assertNull(store.readSession(new SessionCondition()));
        when(jedis.hgetAll("SEATA_GLOBAL_42")).thenReturn(BeanUtils.objectToMap(global()));
        when(jedis.lrange("SEATA_BRANCHES_" + xid, 0, 20)).thenReturn(Collections.singletonList("SEATA_BRANCH_7"));
        when(pipeline.syncAndReturnAll()).thenReturn(Arrays.asList(null, BeanUtils.objectToMap(branch())));
        GlobalSession session = store.readSession(xid);
        assertEquals(xid, session.getXid());
        assertEquals(1, session.getBranchSessions().size());
        assertEquals(7L, session.getBranchSessions().get(0).getBranchId());
        assertEquals(1, store.findBranchSessionByXid(xid).size());
        assertEquals(1, store.readSession(condition).size());
        assertEquals(1, store.readSession(new SessionCondition(xid)).size());
        SessionManager rootSessionManager = mock(SessionManager.class);
        try (MockedStatic<SessionHolder> holder = mockStatic(SessionHolder.class)) {
            holder.when(SessionHolder::getRootSessionManager).thenReturn(rootSessionManager);
            GlobalSession lazySession = store.readSession(xid, false);
            assertEquals(xid, lazySession.getXid());
            verifyNoInteractions(rootSessionManager);
            assertTrue(lazySession.getBranchSessions().isEmpty());
            verify(rootSessionManager).findGlobalSession(xid, true);
        }
    }

    @Test
    void statusPaginationCountsAndLimitsResults() {
        RedisTransactionStoreManager reader = spy(store);
        GlobalSession session = new GlobalSession();
        doReturn(session).when(reader).readSession(anyString(), anyBoolean());
        when(pipeline.syncAndReturnAll()).thenReturn(Arrays.asList(2L, 1L));
        assertEquals(
                3L, reader.countByGlobalSessions(new GlobalStatus[] {GlobalStatus.Begin, GlobalStatus.Committing}));
        when(jedis.lrange(anyString(), anyLong(), anyLong())).thenReturn(Collections.singletonList(global().getXid()));
        assertEquals(1, reader.findGlobalSessionByPage(1, 1, false).size());
        GlobalSessionParam param = new GlobalSessionParam();
        param.setPageNum(1);
        param.setPageSize(2);
        assertTrue(reader.readSessionStatusByPage(param).isEmpty());
        param.setStatus(1);
        assertEquals(1, reader.readSessionStatusByPage(param).size());
        reader.setLogQueryLimit(1);
        assertEquals(
                1,
                reader.readSession(new GlobalStatus[] {GlobalStatus.Begin, GlobalStatus.Committing}, false)
                        .size());
        reader.setLogQueryLimit(0);
        assertTrue(reader.readSession(new GlobalStatus[] {GlobalStatus.Begin, GlobalStatus.Committing}, false)
                .isEmpty());
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList(1L));
        assertTrue(reader.readSortByTimeoutBeginSessions(false).isEmpty());
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.emptyList());
        assertEquals(0L, reader.countByGlobalSessions(new GlobalStatus[0]));
    }

    @Test
    void timeoutQueryLoadsBranchesAndDispatchesConditions() {
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(1L), Collections.singletonList(BeanUtils.objectToMap(global())));
        when(jedis.zrangeByScore(eq("SEATA_BEGIN_TRANSACTIONS"), eq(0D), anyDouble(), eq(0), eq(1)))
                .thenReturn(Collections.singletonList("SEATA_GLOBAL_42"));
        assertEquals(
                global().getXid(),
                store.readSortByTimeoutBeginSessions(true).get(0).getXid());
        RedisTransactionStoreManager reader = spy(store);
        doReturn(Collections.emptyList()).when(reader).readSortByTimeoutBeginSessions(anyBoolean());
        doReturn(Collections.emptyList()).when(reader).readSession(any(GlobalStatus[].class), anyBoolean());
        reader.readSession(new SessionCondition(GlobalStatus.Begin));
        reader.readSession(new SessionCondition(GlobalStatus.Committing));
        verify(reader).readSortByTimeoutBeginSessions(true);
        verify(reader).readSession(new GlobalStatus[] {GlobalStatus.Committing}, true);
    }

    @Test
    void sessionWritesDispatchToGlobalAndBranchStores() {
        org.apache.seata.server.session.GlobalSession global =
                new org.apache.seata.server.session.GlobalSession("app", "group", "order", 1000);
        global.setXid("127.0.0.1:8091:42");
        global.setTransactionId(42L);
        global.setStatus(GlobalStatus.Begin);
        org.apache.seata.server.session.BranchSession branch = new org.apache.seata.server.session.BranchSession();
        branch.setXid(global.getXid());
        branch.setTransactionId(42L);
        branch.setBranchId(7L);
        branch.setBranchType(org.apache.seata.core.model.BranchType.AT);
        branch.setStatus(org.apache.seata.core.model.BranchStatus.Registered);
        assertTrue(store.writeSession(LogOperation.GLOBAL_ADD, global));
        assertTrue(store.writeSession(LogOperation.BRANCH_ADD, branch));
        verify(pipeline).hmset(eq("SEATA_GLOBAL_42"), anyMap());
        verify(pipeline).hmset(eq("SEATA_BRANCH_7"), anyMap());
    }

    @Test
    void batchDeleteGlobalSessionsUsesPipelinedCheckAndDelete() {
        assertTrue(store.removeGlobalSessions(null));
        assertTrue(store.removeGlobalSessions(Collections.emptyList()));
        assertTrue(store.removeGlobalSessions(Collections.singletonList(null)));
        assertTrue(store.deleteGlobalTransactionDOs(null));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.emptyList()));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(null)));
        factory.verify(JedisPooledFactory::getJedisInstance, never());

        GlobalSession beginSession = new GlobalSession("app", "group", "tx1", 1000);
        beginSession.setXid("127.0.0.1:8091:101");
        beginSession.setTransactionId(101L);
        beginSession.setStatus(GlobalStatus.Begin);

        GlobalSession unknownSession = new GlobalSession("app", "group", "tx2", 1000);
        unknownSession.setXid("127.0.0.1:8091:102");
        unknownSession.setTransactionId(102L);
        unknownSession.setStatus(GlobalStatus.UnKnown);

        GlobalSession committedSession = new GlobalSession("app", "group", "tx3", 1000);
        committedSession.setXid("127.0.0.1:8091:103");
        committedSession.setTransactionId(103L);
        committedSession.setStatus(GlobalStatus.Committed);

        GlobalSession missingSession = new GlobalSession("app", "group", "tx4", 1000);
        missingSession.setXid("127.0.0.1:8091:104");
        missingSession.setTransactionId(104L);
        missingSession.setStatus(GlobalStatus.Begin);

        when(pipeline.syncAndReturnAll())
                .thenReturn(Arrays.asList(
                        Arrays.asList(beginSession.getXid(), String.valueOf(GlobalStatus.Begin.getCode())),
                        Arrays.asList(unknownSession.getXid(), String.valueOf(GlobalStatus.UnKnown.getCode())),
                        Arrays.asList(committedSession.getXid(), String.valueOf(GlobalStatus.Committed.getCode())),
                        Arrays.asList(null, null)));
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));

        assertTrue(store.removeGlobalSessions(
                Arrays.asList(beginSession, unknownSession, committedSession, missingSession)));

        verify(jedis).watch("SEATA_GLOBAL_101", "SEATA_GLOBAL_102", "SEATA_GLOBAL_103", "SEATA_GLOBAL_104");
        verify(pipeline).hmget("SEATA_GLOBAL_101", "xid", "status");
        verify(pipeline).hmget("SEATA_GLOBAL_102", "xid", "status");
        verify(pipeline).hmget("SEATA_GLOBAL_103", "xid", "status");
        verify(pipeline).hmget("SEATA_GLOBAL_104", "xid", "status");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Begin.getCode(), 0, beginSession.getXid());
        verify(transaction).del("SEATA_GLOBAL_101");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_101");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.UnKnown.getCode(), 0, unknownSession.getXid());
        verify(transaction).del("SEATA_GLOBAL_102");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_102");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, committedSession.getXid());
        verify(transaction).del("SEATA_GLOBAL_103");
        verify(transaction, never()).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_103");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Begin.getCode(), 0, missingSession.getXid());
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_104");
        verify(transaction, never()).del("SEATA_GLOBAL_104");
        verify(transaction, times(1)).exec();
        verify(jedis, times(1)).pipelined();
        verify(jedis, times(1)).multi();
        verify(jedis, never()).unwatch();
        verify(jedis, times(1)).close();
    }

    @Test
    void batchDeleteIsIdempotentWhenAllMissingAndWrapsErrors() {
        GlobalTransactionDO missingBegin = global();
        GlobalTransactionDO missingUnknown = global();
        missingUnknown.setTransactionId(43L);
        missingUnknown.setXid("127.0.0.1:8091:43");
        missingUnknown.setStatus(GlobalStatus.UnKnown.getCode());

        when(pipeline.syncAndReturnAll()).thenReturn(Arrays.asList(Arrays.asList(null, null), Arrays.asList("", null)));
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));
        assertTrue(store.deleteGlobalTransactionDOs(Arrays.asList(missingBegin, missingUnknown)));
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Begin.getCode(), 0, missingBegin.getXid());
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_42");
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.UnKnown.getCode(), 0, missingUnknown.getXid());
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_43");
        verify(transaction, never()).del(anyString());
        verify(transaction, times(1)).exec();
        verify(jedis, never()).unwatch();

        clearInvocations(jedis, pipeline, transaction);
        GlobalTransactionDO missingCommitted = global();
        missingCommitted.setTransactionId(44L);
        missingCommitted.setXid("127.0.0.1:8091:44");
        missingCommitted.setStatus(GlobalStatus.Committed.getCode());
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList(Arrays.asList(null, null)));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(missingCommitted)));
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, missingCommitted.getXid());
        verify(transaction, never()).zrem(anyString(), anyString());
        verify(transaction, never()).del(anyString());

        clearInvocations(jedis, pipeline, transaction);
        GlobalTransactionDO emptyMissing = new GlobalTransactionDO();
        emptyMissing.setTransactionId(45L);
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList(Arrays.asList(null, null)));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(emptyMissing)));
        verify(jedis, never()).multi();
        verify(jedis, times(1)).unwatch();

        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList(new RuntimeException("redis err")));
        assertThrows(
                RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(missingBegin)));
        verify(jedis, times(1)).unwatch();

        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(Arrays.asList(new JedisDataException("ERR"), null)));
        assertThrows(
                RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(missingBegin)));
        verify(jedis, times(1)).unwatch();

        factory.when(JedisPooledFactory::getJedisInstance).thenThrow(new IllegalStateException("offline"));
        assertThrows(
                RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(missingBegin)));
    }

    @Test
    void batchDeletePropagatesCommandErrorsFromExec() {
        GlobalTransactionDO item = global();
        item.setStatus(GlobalStatus.Committed.getCode());

        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.Committed.getCode()))));
        when(transaction.exec())
                .thenReturn(Arrays.asList(
                        1L, new JedisDataException("READONLY You can't write against a read only replica.")));

        RedisException exception = assertThrows(
                RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(item)));
        assertInstanceOf(JedisDataException.class, exception.getCause());
    }

    @Test
    void batchDeleteUsesPersistedStatusAndCleansTimeoutIndex() {
        GlobalTransactionDO asyncToCommitted = global();
        asyncToCommitted.setTransactionId(201L);
        asyncToCommitted.setXid("127.0.0.1:8091:201");
        asyncToCommitted.setStatus(GlobalStatus.AsyncCommitting.getCode());

        GlobalTransactionDO beginToCommitted = global();
        beginToCommitted.setTransactionId(202L);
        beginToCommitted.setXid("127.0.0.1:8091:202");
        beginToCommitted.setStatus(GlobalStatus.Begin.getCode());

        GlobalTransactionDO committedToBegin = global();
        committedToBegin.setTransactionId(203L);
        committedToBegin.setXid("127.0.0.1:8091:203");
        committedToBegin.setStatus(GlobalStatus.Committed.getCode());

        GlobalTransactionDO missingPersistedStatus = global();
        missingPersistedStatus.setTransactionId(204L);
        missingPersistedStatus.setXid("127.0.0.1:8091:204");
        missingPersistedStatus.setStatus(GlobalStatus.AsyncCommitting.getCode());

        GlobalTransactionDO invalidPersistedStatus = global();
        invalidPersistedStatus.setTransactionId(205L);
        invalidPersistedStatus.setXid("127.0.0.1:8091:205");
        invalidPersistedStatus.setStatus(GlobalStatus.Rollbacking.getCode());

        when(pipeline.syncAndReturnAll())
                .thenReturn(Arrays.asList(
                        Arrays.asList(asyncToCommitted.getXid(), String.valueOf(GlobalStatus.Committed.getCode())),
                        Arrays.asList(beginToCommitted.getXid(), String.valueOf(GlobalStatus.Committed.getCode())),
                        Arrays.asList(committedToBegin.getXid(), String.valueOf(GlobalStatus.Begin.getCode())),
                        Arrays.asList(missingPersistedStatus.getXid(), null),
                        Arrays.asList(invalidPersistedStatus.getXid(), "invalid-status")));
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));

        assertTrue(store.deleteGlobalTransactionDOs(Arrays.asList(
                asyncToCommitted, beginToCommitted, committedToBegin, missingPersistedStatus, invalidPersistedStatus)));

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, asyncToCommitted.getXid());
        verify(transaction, never())
                .lrem("SEATA_STATUS_" + GlobalStatus.AsyncCommitting.getCode(), 0, asyncToCommitted.getXid());
        verify(transaction).del("SEATA_GLOBAL_201");
        verify(transaction, never()).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_201");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, beginToCommitted.getXid());
        verify(transaction).del("SEATA_GLOBAL_202");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_202");

        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Begin.getCode(), 0, committedToBegin.getXid());
        verify(transaction).del("SEATA_GLOBAL_203");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_203");

        verify(transaction)
                .lrem("SEATA_STATUS_" + GlobalStatus.AsyncCommitting.getCode(), 0, missingPersistedStatus.getXid());
        verify(transaction).del("SEATA_GLOBAL_204");

        verify(transaction)
                .lrem("SEATA_STATUS_" + GlobalStatus.Rollbacking.getCode(), 0, invalidPersistedStatus.getXid());
        verify(transaction).del("SEATA_GLOBAL_205");
    }

    @Test
    void batchDeleteRetriesPerItemOnWatchAbortAndUnwatchesOnFailure() {
        GlobalTransactionDO item = global();
        item.setTransactionId(301L);
        item.setXid("127.0.0.1:8091:301");
        item.setStatus(GlobalStatus.AsyncCommitting.getCode());

        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.AsyncCommitting.getCode()))));
        when(jedis.hmget("SEATA_GLOBAL_301", "xid", "status"))
                .thenReturn(Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.Committed.getCode())));
        when(transaction.exec()).thenReturn(null, Arrays.asList(1L, 1L));

        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(item)));
        verify(jedis, times(2)).watch("SEATA_GLOBAL_301");
        verify(jedis).hmget("SEATA_GLOBAL_301", "xid", "status");
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, item.getXid());
        verify(transaction, times(2)).del("SEATA_GLOBAL_301");
        verify(transaction, times(2)).exec();
        verify(jedis, never()).unwatch();

        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.AsyncCommitting.getCode()))));
        when(jedis.hmget("SEATA_GLOBAL_301", "xid", "status"))
                .thenReturn(Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.Committed.getCode())));
        when(transaction.exec()).thenReturn(null, Arrays.asList(1L, new JedisDataException("NOPERM")));
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(item)));

        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.AsyncCommitting.getCode()))));
        when(jedis.hmget("SEATA_GLOBAL_301", "xid", "status"))
                .thenReturn(Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.Committed.getCode())));
        when(transaction.exec()).thenReturn(null);
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(item)));
        verify(jedis, times(RedisTransactionStoreManager.MAX_WATCH_DELETE_RETRIES + 1))
                .watch(any(String[].class));

        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(item.getXid(), String.valueOf(GlobalStatus.AsyncCommitting.getCode()))));
        when(transaction.exec()).thenReturn(null);
        when(jedis.hmget("SEATA_GLOBAL_301", "xid", "status")).thenThrow(new JedisDataException("boom"));
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(item)));
        verify(jedis, times(1)).unwatch();
    }

    @Test
    void batchDeleteChunksLargeBatchesAcrossPipelines() {
        int total = RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE + 20;
        List<GlobalTransactionDO> items = new ArrayList<>(total);
        List<Object> firstChunkFields = new ArrayList<>(RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE);
        List<Object> secondChunkFields = new ArrayList<>(20);
        String committedStatus = String.valueOf(GlobalStatus.Committed.getCode());
        for (int i = 0; i < total; i++) {
            GlobalTransactionDO item = new GlobalTransactionDO();
            String xid = "127.0.0.1:8091:" + (1000 + i);
            item.setXid(xid);
            item.setTransactionId(1000L + i);
            item.setStatus(GlobalStatus.Committed.getCode());
            items.add(item);
            if (i < RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE) {
                firstChunkFields.add(Arrays.asList(xid, committedStatus));
            } else {
                secondChunkFields.add(Arrays.asList(xid, committedStatus));
            }
        }
        when(pipeline.syncAndReturnAll()).thenReturn(firstChunkFields, secondChunkFields);
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));

        assertTrue(store.deleteGlobalTransactionDOs(items));
        // 2 chunks: each chunk watches keys, checks via pipeline, and executes MULTI/EXEC transaction
        verify(jedis, times(2)).close();
        verify(jedis, times(2)).watch(any(String[].class));
        verify(jedis, times(2)).pipelined();
        verify(jedis, times(2)).multi();
        verify(pipeline, times(2)).syncAndReturnAll();
        verify(pipeline, times(total)).hmget(anyString(), eq("xid"), eq("status"));
        verify(transaction, times(2)).exec();
        verify(transaction, times(total)).del(anyString());
    }

    @Test
    void batchDeleteHandlesEdgeRepliesUnwatchErrorsAndEmptyRetryAction() {
        // Null pipeline reply list, null entry, empty list, single-element list, and missing status on existing hash
        GlobalTransactionDO nullReplyItem = global();
        nullReplyItem.setTransactionId(401L);
        nullReplyItem.setXid("127.0.0.1:8091:401");
        nullReplyItem.setStatus(GlobalStatus.Committed.getCode());
        when(pipeline.syncAndReturnAll()).thenReturn(null);
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(nullReplyItem)));
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.Committed.getCode(), 0, nullReplyItem.getXid());

        clearInvocations(jedis, pipeline, transaction);
        GlobalTransactionDO existingNoStatus = new GlobalTransactionDO();
        existingNoStatus.setTransactionId(402L);
        existingNoStatus.setXid("127.0.0.1:8091:402");
        GlobalTransactionDO existingUnknownStatus = global();
        existingUnknownStatus.setTransactionId(403L);
        existingUnknownStatus.setXid("127.0.0.1:8091:403");
        existingUnknownStatus.setStatus(GlobalStatus.Committed.getCode());
        GlobalTransactionDO emptyListMissing = new GlobalTransactionDO();
        emptyListMissing.setTransactionId(404L);
        emptyListMissing.setStatus(GlobalStatus.Committed.getCode());
        when(pipeline.syncAndReturnAll())
                .thenReturn(Arrays.asList(
                        Collections.singletonList(existingNoStatus.getXid()),
                        Arrays.asList(existingUnknownStatus.getXid(), String.valueOf(GlobalStatus.UnKnown.getCode())),
                        Collections.emptyList(),
                        null));
        GlobalTransactionDO nullEntryMissing = new GlobalTransactionDO();
        nullEntryMissing.setTransactionId(405L);
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));
        assertTrue(store.deleteGlobalTransactionDOs(
                Arrays.asList(existingNoStatus, existingUnknownStatus, emptyListMissing, nullEntryMissing)));
        verify(transaction).del("SEATA_GLOBAL_402");
        verify(transaction, never()).lrem(anyString(), eq(0L), eq(existingNoStatus.getXid()));
        verify(transaction).lrem("SEATA_STATUS_" + GlobalStatus.UnKnown.getCode(), 0, existingUnknownStatus.getXid());
        verify(transaction).del("SEATA_GLOBAL_403");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_403");

        // Unexpected non-List HMGET reply type throws RedisException and safely suppresses unwatch error
        clearInvocations(jedis, pipeline, transaction);
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList("unexpected-string"));
        when(jedis.unwatch()).thenThrow(new RuntimeException("unwatch failed"));
        RedisException typeEx = assertThrows(
                RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(nullReplyItem)));
        assertTrue(typeEx.getMessage().contains("Unexpected Redis HMGET reply type"));
        verify(jedis, times(1)).unwatch();

        // Watch retry exits cleanly and unwatches when the concurrently deleted item has no cleanup commands
        clearInvocations(jedis, pipeline, transaction);
        reset(jedis);
        when(jedis.pipelined()).thenReturn(pipeline);
        when(jedis.multi()).thenReturn(transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(Collections.singletonList(existingNoStatus.getXid())));
        when(transaction.exec()).thenReturn(null);
        when(jedis.hmget("SEATA_GLOBAL_402", "xid", "status")).thenReturn(Arrays.asList(null, null));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(existingNoStatus)));
        verify(jedis, times(1)).unwatch();
    }
}
