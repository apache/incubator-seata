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

import org.apache.seata.common.exception.RedisException;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.core.store.BranchTransactionDO;
import org.apache.seata.core.store.GlobalTransactionDO;
import org.apache.seata.server.BaseSpringBootTest;
import org.apache.seata.server.session.GlobalSession;
import org.apache.seata.server.storage.redis.JedisPooledFactory;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisNoScriptException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisLuaStoreUnitTest extends BaseSpringBootTest {
    private Jedis jedis;
    private MockedStatic<JedisPooledFactory> factory;
    private RedisLuaTransactionStoreManager store;
    private Map<String, String> scripts;
    private Map<String, String> previous;

    @BeforeEach
    void open() {
        scripts = (Map<String, String>)
                ReflectionTestUtils.getField(RedisLuaTransactionStoreManager.class, "LOCK_SHA_MAP");
        previous = new HashMap<>(scripts);
        scripts.clear();
        jedis = mock(Jedis.class);
        when(jedis.scriptLoad(anyString())).thenReturn("sha");
        factory = mockStatic(JedisPooledFactory.class);
        factory.when(JedisPooledFactory::getJedisInstance).thenReturn(jedis);
        store = new RedisLuaTransactionStoreManager();
    }

    @AfterEach
    void close() {
        scripts.clear();
        scripts.putAll(previous);
        factory.close();
    }

    private GlobalTransactionDO global() {
        GlobalTransactionDO g = new GlobalTransactionDO();
        g.setXid("host:8091:42");
        g.setTransactionId(42L);
        g.setStatus(GlobalStatus.Committing.getCode());
        g.setBeginTime(100L);
        g.setTimeout(1000);
        return g;
    }

    private BranchTransactionDO branch() {
        BranchTransactionDO b = new BranchTransactionDO();
        b.setBranchId(7L);
        b.setTransactionId(42L);
        b.setXid("host:8091:42");
        b.setStatus(1);
        b.setApplicationData("payload");
        return b;
    }

    @Test
    void writesCarryTransactionKeysAndTimeoutIndex() {
        assertTrue(store.insertGlobalTransactionDO(global()));
        assertTrue(store.insertBranchTransactionDO(branch()));
        verify(jedis)
                .evalsha(
                        eq("sha"),
                        argThat(k -> k.contains("SEATA_GLOBAL_42") && k.contains("SEATA_BEGIN_TRANSACTIONS")),
                        argThat(a -> a.contains("1100") && a.get(0).equals("global")));
        verify(jedis).evalsha(eq("sha"), argThat(k -> k.contains("SEATA_BRANCH_7")), argThat(a -> a.get(0)
                .equals("branch")));
        assertTrue(store.deleteGlobalTransactionDO(global()));
        verify(jedis)
                .evalsha(
                        "sha",
                        Arrays.asList(
                                "SEATA_GLOBAL_42",
                                "SEATA_STATUS_" + GlobalStatus.Committing.getCode(),
                                "xid",
                                "SEATA_BEGIN_TRANSACTIONS",
                                "status"),
                        Arrays.asList("global", "host:8091:42", String.valueOf(GlobalStatus.Committing.getCode())));
        assertTrue(store.deleteBranchTransactionDO(branch()));
        verify(jedis)
                .evalsha(
                        "sha",
                        Arrays.asList("SEATA_BRANCH_7", "SEATA_BRANCHES_host:8091:42", "xid"),
                        Collections.singletonList("branch"));
    }

    @Test
    void updatesInterpretScriptResultsAndReloadEvictedScript() {
        when(jedis.evalsha(anyString(), anyList(), anyList()))
                .thenThrow(new JedisNoScriptException("evicted"))
                .thenReturn("{\"success\":true}");
        assertTrue(store.updateBranchTransactionDO(branch()));
        assertTrue(store.updateGlobalTransactionDO(global()));
        verify(jedis, times(3)).evalsha(anyString(), anyList(), anyList());
        when(jedis.evalsha(anyString(), anyList(), anyList()))
                .thenReturn("{\"success\":false,\"status\":\"NotExisted\"}");
        assertThrows(RedisException.class, () -> store.updateBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(global()));
        when(jedis.evalsha(anyString(), anyList(), anyList()))
                .thenReturn("{\"success\":false,\"status\":\"ChangeStatusFail\",\"data\":\"9\"}");
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(global()));
    }

    @Test
    void failedScriptLoadFallsBackToPipeline() {
        when(jedis.scriptLoad(anyString())).thenThrow(new UnsupportedOperationException("no scripting"));
        store = new RedisLuaTransactionStoreManager();
        assertTrue(scripts.isEmpty());
        Pipeline pipeline = mock(Pipeline.class);
        when(jedis.pipelined()).thenReturn(pipeline);
        assertTrue(store.insertGlobalTransactionDO(global()));
        assertTrue(store.insertBranchTransactionDO(branch()));
        assertTrue(store.deleteGlobalTransactionDO(global()));
        assertTrue(store.deleteBranchTransactionDO(branch()));
        when(jedis.hget("SEATA_BRANCH_7", "status")).thenReturn("1");
        assertTrue(store.updateBranchTransactionDO(branch()));
        when(jedis.hmget(anyString(), any(String[].class))).thenReturn(Arrays.asList("2", "100"));
        assertTrue(store.updateGlobalTransactionDO(global()));
        verify(pipeline, times(2)).sync();
    }

    @Test
    void everyScriptWriteWrapsConnectionFailure() {
        factory.when(JedisPooledFactory::getJedisInstance).thenThrow(new IllegalStateException("offline"));
        assertThrows(RedisException.class, () -> store.insertGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.updateGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDO(global()));
        assertThrows(RedisException.class, () -> store.insertBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.updateBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.deleteBranchTransactionDO(branch()));
        assertThrows(RedisException.class, () -> store.deleteGlobalTransactionDOs(Collections.singletonList(global())));
    }

    @Test
    void batchDeleteExecutesPipelinedLuaAndHandlesNoScriptAndFallback() {
        assertTrue(store.deleteGlobalTransactionDOs(null));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.emptyList()));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(null)));

        Pipeline pipeline = mock(Pipeline.class);
        when(jedis.pipelined()).thenReturn(pipeline);
        when(pipeline.syncAndReturnAll()).thenReturn(Arrays.asList("true", "true"));

        GlobalSession s1 = new GlobalSession("app", "group", "tx1", 1000);
        s1.setXid("host:8091:42");
        s1.setTransactionId(42L);
        s1.setStatus(GlobalStatus.Begin);
        GlobalSession s2 = new GlobalSession("app", "group", "tx2", 1000);
        s2.setXid("host:8091:43");
        s2.setTransactionId(43L);
        s2.setStatus(GlobalStatus.Committed);

        assertTrue(store.removeGlobalSessions(Arrays.asList(s1, s2)));
        verify(pipeline)
                .evalsha(
                        "sha",
                        Arrays.asList(
                                "SEATA_GLOBAL_42",
                                "SEATA_STATUS_" + GlobalStatus.Begin.getCode(),
                                "xid",
                                "SEATA_BEGIN_TRANSACTIONS",
                                "status"),
                        Arrays.asList("global", "host:8091:42", String.valueOf(GlobalStatus.Begin.getCode())));
        verify(pipeline)
                .evalsha(
                        "sha",
                        Arrays.asList(
                                "SEATA_GLOBAL_43",
                                "SEATA_STATUS_" + GlobalStatus.Committed.getCode(),
                                "xid",
                                "SEATA_BEGIN_TRANSACTIONS",
                                "status"),
                        Arrays.asList("global", "host:8091:43", String.valueOf(GlobalStatus.Committed.getCode())));

        // Evicted script triggers reload via LuaParser.jedisEvalSha and pipelined retry for remaining items
        clearInvocations(jedis, pipeline);
        when(pipeline.syncAndReturnAll())
                .thenReturn(
                        Arrays.asList(new JedisNoScriptException("evicted"), new JedisNoScriptException("evicted")),
                        Collections.singletonList("true"));
        when(jedis.evalsha(anyString(), anyList(), anyList()))
                .thenThrow(new JedisNoScriptException("evicted"))
                .thenReturn("true");
        assertTrue(store.removeGlobalSessions(Arrays.asList(s1, s2)));
        verify(jedis, times(1)).scriptLoad(anyString());
        verify(jedis, times(2)).evalsha(eq("sha"), anyList(), anyList());
        verify(jedis, times(2)).pipelined();

        // Retry pipeline failure after NOSCRIPT recovery propagates as RedisException
        clearInvocations(jedis, pipeline);
        when(pipeline.syncAndReturnAll())
                .thenReturn(
                        Arrays.asList(new JedisNoScriptException("evicted"), new JedisNoScriptException("evicted")),
                        Collections.singletonList(new JedisDataException("retry boom")));
        when(jedis.evalsha(anyString(), anyList(), anyList()))
                .thenThrow(new JedisNoScriptException("evicted"))
                .thenReturn("true");
        assertThrows(RedisException.class, () -> store.removeGlobalSessions(Arrays.asList(s1, s2)));
        verify(jedis, times(1)).scriptLoad(anyString());

        // Non-NoScript error propagates as RedisException
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList(new JedisDataException("boom")));
        assertThrows(RedisException.class, () -> store.removeGlobalSessions(Collections.singletonList(s1)));

        // When script SHA is absent, fall back to superclass pipeline deletion
        scripts.clear();
        clearInvocations(jedis, pipeline);
        Transaction transaction = mock(Transaction.class);
        when(jedis.multi()).thenReturn(transaction);
        when(pipeline.syncAndReturnAll())
                .thenReturn(Collections.singletonList(
                        Arrays.asList(s1.getXid(), String.valueOf(GlobalStatus.Begin.getCode()))));
        when(transaction.exec()).thenReturn(Collections.singletonList(1L));
        assertTrue(store.removeGlobalSessions(Collections.singletonList(s1)));
        verify(jedis).watch("SEATA_GLOBAL_42");
        verify(pipeline).hmget("SEATA_GLOBAL_42", "xid", "status");
        verify(transaction).lrem("SEATA_STATUS_1", 0, s1.getXid());
        verify(transaction).del("SEATA_GLOBAL_42");
        verify(transaction).zrem("SEATA_BEGIN_TRANSACTIONS", "SEATA_GLOBAL_42");
        verify(transaction).exec();
    }

    @Test
    void deleteGlobalLuaScriptReadsPersistedStatusAndCleansMissingIndexes() throws IOException {
        Path luaPath = Paths.get("src/main/resources/lua/redisStore/deleteTransactionDO.lua");
        if (!Files.exists(luaPath)) {
            luaPath = Paths.get("server/src/main/resources/lua/redisStore/deleteTransactionDO.lua");
        }
        assertTrue(Files.exists(luaPath), "deleteTransactionDO.lua should exist in main resources");
        String deleteScript = Files.readAllLines(luaPath, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining(" "))
                .replaceAll("\\s+", " ");

        assertFalse(deleteScript.contains("--"));
        assertTrue(deleteScript.contains("KEYS[5]"));
        assertTrue(deleteScript.contains("redis.call('HMGET', branchOrGlobalKey, redisKeyXID, statusField)"));
        assertTrue(deleteScript.contains("'SEATA_STATUS_' .. tostring(persistedStatus)"));
        assertTrue(deleteScript.contains("redis.call('LREM', actualListKey, 0, targetXid)"));
        assertTrue(deleteScript.contains(
                "if (xid and string.len(tostring(xid)) > 0) then redis.call('LREM', listKey, 0, xid); end"));
        assertTrue(
                deleteScript.contains(
                        "if (callerStatus == 1 or callerStatus == 0) then redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, branchOrGlobalKey); end"));
        assertTrue(
                deleteScript.contains(
                        "if (actualStatus == 1 or actualStatus == 0 or callerStatus == 1 or callerStatus == 0) then redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, branchOrGlobalKey); end"));
        assertTrue(deleteScript.contains(
                "if (type == 'branch') then local existedXid = redis.call('HGET', branchOrGlobalKey, redisKeyXID);"));

        GlobalTransactionDO asyncCommittingDO = global();
        asyncCommittingDO.setStatus(GlobalStatus.AsyncCommitting.getCode());
        List<String> expectedKeys = Arrays.asList(
                "SEATA_GLOBAL_42",
                "SEATA_STATUS_" + GlobalStatus.AsyncCommitting.getCode(),
                "xid",
                "SEATA_BEGIN_TRANSACTIONS",
                "status");
        List<String> expectedArgs = Arrays.asList(
                "global", asyncCommittingDO.getXid(), String.valueOf(GlobalStatus.AsyncCommitting.getCode()));

        assertTrue(store.deleteGlobalTransactionDO(asyncCommittingDO));
        verify(jedis).evalsha("sha", expectedKeys, expectedArgs);

        Pipeline pipeline = mock(Pipeline.class);
        when(jedis.pipelined()).thenReturn(pipeline);
        when(pipeline.syncAndReturnAll()).thenReturn(Collections.singletonList("true"));
        assertTrue(store.deleteGlobalTransactionDOs(Collections.singletonList(asyncCommittingDO)));
        verify(pipeline).evalsha("sha", expectedKeys, expectedArgs);
    }

    @Test
    void batchDeleteLuaChunksLargeBatchesAcrossPipelines() {
        int total = RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE + 20;
        List<GlobalTransactionDO> items = new ArrayList<>(total);
        List<Object> firstChunkResults = new ArrayList<>(RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE);
        List<Object> secondChunkResults = new ArrayList<>(20);
        for (int i = 0; i < total; i++) {
            GlobalTransactionDO item = new GlobalTransactionDO();
            item.setXid("host:8091:" + (2000 + i));
            item.setTransactionId(2000L + i);
            item.setStatus(GlobalStatus.Committed.getCode());
            items.add(item);
            if (i < RedisTransactionStoreManager.MAX_BATCH_DELETE_SIZE) {
                firstChunkResults.add("true");
            } else {
                secondChunkResults.add("true");
            }
        }
        Pipeline pipeline = mock(Pipeline.class);
        when(jedis.pipelined()).thenReturn(pipeline);
        when(pipeline.syncAndReturnAll()).thenReturn(firstChunkResults, secondChunkResults);

        clearInvocations(jedis);
        assertTrue(store.deleteGlobalTransactionDOs(items));
        verify(jedis, times(2)).close();
        verify(jedis, times(2)).pipelined();
        verify(pipeline, times(2)).syncAndReturnAll();
        verify(pipeline, times(total)).evalsha(eq("sha"), anyList(), anyList());
    }
}
