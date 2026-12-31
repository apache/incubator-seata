--
-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements.  See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License.  You may obtain a copy of the License at
--
--     http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.
--

-- Batch-only global transaction deletion script.
-- Removes the global hash together with its persisted status index atomically,
-- and cleans stale indexes using the caller snapshot when the hash is already missing.

-- param description
-- KEYS[1] globalKey
-- KEYS[2] listKey (caller snapshot status list key, or empty string)
-- KEYS[3] REDIS_KEY_GLOBAL_XID
-- KEYS[4] REDIS_SEATA_BEGIN_TRANSACTIONS_KEY
-- KEYS[5] REDIS_KEY_GLOBAL_STATUS
-- ARGV[1] globalTransactionDO xid
-- ARGV[2] globalTransactionDO status

local globalKey = KEYS[1];
local listKey = KEYS[2];
local redisKeyXID = KEYS[3];
local REDIS_SEATA_BEGIN_TRANSACTIONS_KEY = KEYS[4];
local statusField = KEYS[5] or 'status';
local xid = ARGV[1];
local callerStatus = tonumber(ARGV[2]);

local values = redis.call('HMGET', globalKey, redisKeyXID, statusField);
local existedXid = values[1];
local persistedStatusRaw = values[2];
if (not existedXid or string.len(tostring(existedXid)) == 0) then
    if (listKey and string.len(tostring(listKey)) > 0 and xid and string.len(tostring(xid)) > 0) then
        redis.call('LREM', listKey, 0, xid);
    end
    if (callerStatus == 1 or callerStatus == 0) then
        redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, globalKey);
    end
    return 'true';
end

local persistedStatus = tonumber(persistedStatusRaw);
local actualListKey = listKey;
local actualStatus = callerStatus;
if (persistedStatus) then
    actualListKey = 'SEATA_STATUS_' .. tostring(persistedStatus);
    actualStatus = persistedStatus;
end
local targetXid = tostring(existedXid);
if (actualListKey and string.len(tostring(actualListKey)) > 0) then
    redis.call('LREM', actualListKey, 0, targetXid);
end
redis.call('DEL', globalKey);
-- GlobalStatus.Begin or GlobalStatus.UnKnown
if (actualStatus == 1 or actualStatus == 0 or callerStatus == 1 or callerStatus == 0) then
    redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, globalKey);
end

return 'true';
