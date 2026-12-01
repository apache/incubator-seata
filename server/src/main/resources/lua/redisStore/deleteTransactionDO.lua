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

-- User: conghuhu
-- Date: 2022/7/25

-- param description
-- KEYS[1] branchOrGlobalKey
-- KEYS[2] listKey
-- KEYS[3] REDIS_KEY_BRANCH_XID/REDIS_KEY_GLOBAL_XID
-- KEYS[4] REDIS_SEATA_BEGIN_TRANSACTIONS_KEY (only type is global)
-- KEYS[5] REDIS_KEY_GLOBAL_STATUS (only type is global)
-- ARGV[1] type: global or branch
-- ARGV[2] globalTransactionDO xid (only type is global)
-- ARGV[3] globalTransactionDO status (only type is global)

-- init data
local branchOrGlobalKey = KEYS[1];
local listKey = KEYS[2];
local redisKeyXID = KEYS[3];

local type = ARGV[1];

if (type == 'branch') then
    local existedXid = redis.call('HGET', branchOrGlobalKey, redisKeyXID);
    if (not existedXid or string.len(tostring(existedXid)) == 0) then
        return 'true';
    end
    redis.call('LREM', listKey, 0, branchOrGlobalKey);
    redis.call('DEL', branchOrGlobalKey);
elseif (type == 'global') then
    local REDIS_SEATA_BEGIN_TRANSACTIONS_KEY = KEYS[4];
    local statusField = KEYS[5] or 'status';
    local xid = ARGV[2];
    local callerStatus = tonumber(ARGV[3]);
    local values = redis.call('HMGET', branchOrGlobalKey, redisKeyXID, statusField);
    local existedXid = values[1];
    local persistedStatusRaw = values[2];
    if (not existedXid or string.len(tostring(existedXid)) == 0) then
        if (xid and string.len(tostring(xid)) > 0) then
            redis.call('LREM', listKey, 0, xid);
        end
        if (callerStatus == 1 or callerStatus == 0) then
            redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, branchOrGlobalKey);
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
    redis.call('LREM', actualListKey, 0, targetXid);
    redis.call('DEL', branchOrGlobalKey);
    -- GlobalStatus.Begin or GlobalStatus.UnKnown
    if (actualStatus == 1 or actualStatus == 0 or callerStatus == 1 or callerStatus == 0) then
        redis.call('ZREM', REDIS_SEATA_BEGIN_TRANSACTIONS_KEY, branchOrGlobalKey);
    end
end

return 'true';
