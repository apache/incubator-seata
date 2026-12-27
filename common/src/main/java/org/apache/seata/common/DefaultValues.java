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
package org.apache.seata.common;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * The interface Default values.
 */
public interface DefaultValues {
    /**
     * The constant DEFAULT_CLIENT_LOCK_RETRY_INTERVAL.
     */
    int DEFAULT_CLIENT_LOCK_RETRY_INTERVAL = 10;
    /**
     * The constant DEFAULT_TM_DEGRADE_CHECK_ALLOW_TIMES.
     */
    int DEFAULT_TM_DEGRADE_CHECK_ALLOW_TIMES = 10;
    /**
     * The constant DEFAULT_CLIENT_LOCK_RETRY_TIMES.
     */
    int DEFAULT_CLIENT_LOCK_RETRY_TIMES = 30;
    /**
     * The constant DEFAULT_CLIENT_LOCK_RETRY_POLICY_BRANCH_ROLLBACK_ON_CONFLICT.
     */
    boolean DEFAULT_CLIENT_LOCK_RETRY_POLICY_BRANCH_ROLLBACK_ON_CONFLICT = true;
    /**
     * The constant DEFAULT_LOG_EXCEPTION_RATE.
     */
    int DEFAULT_LOG_EXCEPTION_RATE = 100;
    /**
     * The constant DEFAULT_CLIENT_ASYNC_COMMIT_BUFFER_LIMIT.
     */
    int DEFAULT_CLIENT_ASYNC_COMMIT_BUFFER_LIMIT = 10000;
    /**
     * The constant DEFAULT_TM_DEGRADE_CHECK_PERIOD.
     */
    int DEFAULT_TM_DEGRADE_CHECK_PERIOD = 2000;
    /**
     * The constant DEFAULT_CLIENT_REPORT_RETRY_COUNT.
     */
    int DEFAULT_CLIENT_REPORT_RETRY_COUNT = 5;
    /**
     * The constant DEFAULT_CLIENT_REPORT_SUCCESS_ENABLE.
     */
    boolean DEFAULT_CLIENT_REPORT_SUCCESS_ENABLE = false;
    /**
     * The constant DEFAULT_CLIENT_TABLE_META_CHECK_ENABLE.
     */
    boolean DEFAULT_CLIENT_TABLE_META_CHECK_ENABLE = true;
    /**
     * The constant DEFAULT_TABLE_META_CHECKER_INTERVAL.
     */
    long DEFAULT_TABLE_META_CHECKER_INTERVAL = 60000L;
    /**
     * The constant DEFAULT_TM_DEGRADE_CHECK.
     */
    boolean DEFAULT_TM_DEGRADE_CHECK = false;
    /**
     * The constant DEFAULT_CLIENT_SAGA_BRANCH_REGISTER_ENABLE.
     */
    boolean DEFAULT_CLIENT_SAGA_BRANCH_REGISTER_ENABLE = false;

    /**
     * The constant DEFAULT_CLIENT_SAGA_ACTION_STATUS_REPORT_ENABLE.
     */
    boolean DEFAULT_CLIENT_SAGA_ACTION_STATUS_REPORT_ENABLE = false;

    /**
     * The default session store dir
     */
    String DEFAULT_SESSION_STORE_FILE_DIR = "sessionStore";
    /**
     * The constant DEFAULT_CLIENT_SAGA_RETRY_PERSIST_MODE_UPDATE.
     */
    boolean DEFAULT_CLIENT_SAGA_RETRY_PERSIST_MODE_UPDATE = false;
    /**
     * The constant DEFAULT_CLIENT_SAGA_COMPENSATE_PERSIST_MODE_UPDATE.
     */
    boolean DEFAULT_CLIENT_SAGA_COMPENSATE_PERSIST_MODE_UPDATE = false;
    /**
     * The constant DEFAULT_RAFT_SERIALIZATION.
     */
    String DEFAULT_RAFT_SERIALIZATION = "jackson";
    /**
     * The constant DEFAULT_RAFT_COMPRESSOR.
     */
    String DEFAULT_RAFT_COMPRESSOR = "none";

    /**
     * Shutdown timeout default 3s
     */
    int DEFAULT_SHUTDOWN_TIMEOUT_SEC = 13;
    /**
     * The constant DEFAULT_SELECTOR_THREAD_SIZE.
     */
    int DEFAULT_SELECTOR_THREAD_SIZE = -1;
    /**
     * The constant DEFAULT_BOSS_THREAD_SIZE.
     */
    int DEFAULT_BOSS_THREAD_SIZE = 1;

    /**
     * The constant DEFAULT_SELECTOR_THREAD_PREFIX.
     */
    String DEFAULT_SELECTOR_THREAD_PREFIX = "NettyClientSelector";
    /**
     * The constant DEFAULT_WORKER_THREAD_PREFIX.
     */
    String DEFAULT_WORKER_THREAD_PREFIX = "NettyClientWorkerThread";
    /**
     * The constant DEFAULT_ENABLE_CLIENT_BATCH_SEND_REQUEST.
     */
    @Deprecated
    boolean DEFAULT_ENABLE_CLIENT_BATCH_SEND_REQUEST = true;
    /**
     * The constant DEFAULT_ENABLE_CLIENT_USE_SHARED_EVENT_LOOP.
     */
    boolean DEFAULT_ENABLE_CLIENT_USE_SHARED_EVENT_LOOP = false;
    /**
     * The constant DEFAULT_ENABLE_TM_CLIENT_BATCH_SEND_REQUEST.
     */
    boolean DEFAULT_ENABLE_TM_CLIENT_BATCH_SEND_REQUEST = false;
    /**
     * The constant DEFAULT_ENABLE_RM_CLIENT_BATCH_SEND_REQUEST.
     */
    boolean DEFAULT_ENABLE_RM_CLIENT_BATCH_SEND_REQUEST = true;
    /**
     * The constant DEFAULT_ENABLE_TC_SERVER_BATCH_SEND_RESPONSE.
     */
    boolean DEFAULT_ENABLE_TC_SERVER_BATCH_SEND_RESPONSE = false;

    /**
     * The constant DEFAULT_CLIENT_CHANNEL_CHECK_FAIL_FAST.
     */
    boolean DEFAULT_CLIENT_CHANNEL_CHECK_FAIL_FAST = true;

    /**
     * The constant DEFAULT_BOSS_THREAD_PREFIX.
     */
    String DEFAULT_BOSS_THREAD_PREFIX = "NettyBoss";
    /**
     * The constant DEFAULT_NIO_WORKER_THREAD_PREFIX.
     */
    String DEFAULT_NIO_WORKER_THREAD_PREFIX = "NettyServerNIOWorker";
    /**
     * The constant DEFAULT_EXECUTOR_THREAD_PREFIX.
     */
    String DEFAULT_EXECUTOR_THREAD_PREFIX = "NettyServerBizHandler";
    /**
     * The constant DEFAULT_PROTOCOL.
     */
    String DEFAULT_PROTOCOL = "seata";

    /**
     * The default transport thread pool type.
     */
    String DEFAULT_TRANSPORT_THREADPOOL = "auto";

    /**
     * The constant DEFAULT_MIN_HTTP_POOL_SIZE.
     */
    int DEFAULT_MIN_HTTP_POOL_SIZE = 10;

    /**
     * The constant DEFAULT_MAX_HTTP_POOL_SIZE.
     */
    int DEFAULT_MAX_HTTP_POOL_SIZE = 100;

    /**
     * The constant DEFAULT_MAX_HTTP_TASK_QUEUE_SIZE.
     */
    int DEFAULT_MAX_HTTP_TASK_QUEUE_SIZE = 1000;

    /**
     * The constant DEFAULT_HTTP_POOL_KEEP_ALIVE_TIME.
     */
    int DEFAULT_HTTP_POOL_KEEP_ALIVE_TIME = 500;

    /**
     * The constant DEFAULT_SERVER_SOCKET_SEND_BUF_SIZE.
     */
    int DEFAULT_SERVER_SOCKET_SEND_BUF_SIZE = 153600;

    /**
     * The constant DEFAULT_SERVER_SOCKET_RESV_BUF_SIZE.
     */
    int DEFAULT_SERVER_SOCKET_RESV_BUF_SIZE = 153600;

    /**
     * The constant DEFAULT_WRITE_BUFFER_HIGH_WATER_MARK.
     */
    int DEFAULT_WRITE_BUFFER_HIGH_WATER_MARK = 67108864;

    /**
     * The constant DEFAULT_WRITE_BUFFER_LOW_WATER_MARK.
     */
    int DEFAULT_WRITE_BUFFER_LOW_WATER_MARK = 1048576;

    /**
     * The constant DEFAULT_SO_BACK_LOG_SIZE.
     */
    int DEFAULT_SO_BACK_LOG_SIZE = 1024;

    /**
     * The constant DEFAULT_SERVER_CHANNEL_MAX_IDLE_TIME_SECONDS.
     */
    int DEFAULT_SERVER_CHANNEL_MAX_IDLE_TIME_SECONDS = 30;

    int DEFAULT_MAX_RM_REGISTRATION_RESOURCES = 1024;

    int DEFAULT_MAX_RM_REGISTRATION_LENGTH = 1024 * 1024;

    /**
     * The constant DEFAULT_MIN_SERVER_POOL_SIZE.
     */
    int DEFAULT_MIN_SERVER_POOL_SIZE = 50;

    /**
     * The constant DEFAULT_MAX_SERVER_POOL_SIZE.
     */
    int DEFAULT_MAX_SERVER_POOL_SIZE = 500;

    /**
     * The constant DEFAULT_MAX_TASK_QUEUE_SIZE.
     */
    int DEFAULT_MAX_TASK_QUEUE_SIZE = 20000;

    /**
     * The constant DEFAULT_KEEP_ALIVE_TIME.
     */
    int DEFAULT_KEEP_ALIVE_TIME = 500;

    /**
     * The constant DEFAULT_TRANSPORT_HEARTBEAT.
     */
    boolean DEFAULT_TRANSPORT_HEARTBEAT = true;
    /**
     * The constant DEFAULT_TRANSACTION_UNDO_DATA_VALIDATION.
     */
    boolean DEFAULT_TRANSACTION_UNDO_DATA_VALIDATION = true;
    /**
     * The constant DEFAULT_TRANSACTION_UNDO_LOG_SERIALIZATION.
     */
    String DEFAULT_TRANSACTION_UNDO_LOG_SERIALIZATION = "jackson";
    /**
     * The constant DEFAULT_ONLY_CARE_UPDATE_COLUMNS.
     */
    boolean DEFAULT_ONLY_CARE_UPDATE_COLUMNS = true;
    /**
     * The constant  DEFAULT_TRANSACTION_UNDO_LOG_TABLE.
     */
    String DEFAULT_TRANSACTION_UNDO_LOG_TABLE = "undo_log";
    /**
     * The constant DEFAULT_STORE_DB_GLOBAL_TABLE.
     */
    String DEFAULT_STORE_DB_GLOBAL_TABLE = "global_table";

    /**
     * The constant DEFAULT_STORE_DB_BRANCH_TABLE.
     */
    String DEFAULT_STORE_DB_BRANCH_TABLE = "branch_table";

    /**
     * The constant DEFAULT_LOCK_DB_TABLE.
     */
    String DEFAULT_LOCK_DB_TABLE = "lock_table";

    /**
     * the constant DEFAULT_DISTRIBUTED_LOCK_DB_TABLE
     */
    String DEFAULT_DISTRIBUTED_LOCK_DB_TABLE = "distributed_lock";

    /**
     * The constant DEFAULT_TM_COMMIT_RETRY_COUNT.
     */
    int DEFAULT_TM_COMMIT_RETRY_COUNT = 5;
    /**
     * The constant DEFAULT_TM_ROLLBACK_RETRY_COUNT.
     */
    int DEFAULT_TM_ROLLBACK_RETRY_COUNT = 5;
    /**
     * The constant DEFAULT_GLOBAL_TRANSACTION_TIMEOUT.
     */
    int DEFAULT_GLOBAL_TRANSACTION_TIMEOUT = 60000;

    /**
     * The constant DEFAULT_TX_GROUP.
     */
    String DEFAULT_TX_GROUP = "default_tx_group";
    /**
     * The constant DEFAULT_TX_GROUP_OLD.
     */
    @Deprecated
    String DEFAULT_TX_GROUP_OLD = "my_test_tx_group";
    /**
     * The constant DEFAULT_TC_CLUSTER.
     */
    String DEFAULT_TC_CLUSTER = "default";
    /**
     * The constant DEFAULT_GROUPLIST.
     */
    String DEFAULT_GROUPLIST = "127.0.0.1:8091";

    /**
     * The constant DEFAULT_DATA_SOURCE_PROXY_MODE.
     */
    String DEFAULT_DATA_SOURCE_PROXY_MODE = "AT";

    /**
     * The constant DEFAULT_DISABLE_GLOBAL_TRANSACTION.
     */
    boolean DEFAULT_DISABLE_GLOBAL_TRANSACTION = false;

    /**
     * The constant SERVICE_DEFAULT_PORT.
     */
    // currently not use and will be delete in the next version
    @Deprecated
    int SERVICE_DEFAULT_PORT = 8091;

    /**
     * The constant SERVICE_OFFSET_SPRING_BOOT.
     */
    int SERVICE_OFFSET_SPRING_BOOT = 1000;

    /**
     * The constant SERVER_PORT.
     */
    String SERVER_PORT = "seata.server.port";

    /**
     * The constant SERVER_DEFAULT_STORE_MODE.
     */
    String SERVER_DEFAULT_STORE_MODE = "file";

    /**
     * The constant DEFAULT_SAGA_JSON_PARSER.
     */
    String DEFAULT_SAGA_JSON_PARSER = "fastjson";

    /**
     * The default global JSON serializer.
     */
    String BUSINESS_ACTION_CONTEXT_JSON_PARSER = "jackson";

    /**
     * The constant DEFAULT_SERVER_ENABLE_CHECK_AUTH.
     */
    boolean DEFAULT_SERVER_ENABLE_CHECK_AUTH = true;

    /**
     * The constant DEFAULT_LOAD_BALANCE.
     */
    String DEFAULT_LOAD_BALANCE = "XID";
    /**
     * The constant VIRTUAL_NODES_DEFAULT.
     */
    int VIRTUAL_NODES_DEFAULT = 10;

    /**
     * The constant DEFAULT_SEATA_GROUP.
     */
    String DEFAULT_SEATA_GROUP = "default";

    /**
     * the constant DEFAULT_CLIENT_UNDO_COMPRESS_ENABLE
     */
    boolean DEFAULT_CLIENT_UNDO_COMPRESS_ENABLE = true;

    /**
     * the constant DEFAULT_CLIENT_UNDO_COMPRESS_TYPE
     */
    String DEFAULT_CLIENT_UNDO_COMPRESS_TYPE = "zip";

    /**
     * the constant DEFAULT_CLIENT_UNDO_COMPRESS_THRESHOLD
     */
    String DEFAULT_CLIENT_UNDO_COMPRESS_THRESHOLD = "64k";

    /**
     * the constant DEFAULT_RETRY_DEAD_THRESHOLD
     */
    int DEFAULT_RETRY_DEAD_THRESHOLD = 70 * 1000;

    /**
     * the constant DEFAULT_END_STATE_RETRY_DEAD_THRESHOLD
     */
    int DEFAULT_END_STATE_RETRY_DEAD_THRESHOLD = 10 * 1000;

    /**
     * the constant TM_INTERCEPTOR_ORDER
     */
    int TM_INTERCEPTOR_ORDER = Integer.MIN_VALUE + 1000;

    /**
     * the constant TCC_ACTION_INTERCEPTOR_ORDER
     */
    int TCC_ACTION_INTERCEPTOR_ORDER = Integer.MIN_VALUE + 1000;

    /**
     * the constant SAGA_ACTION_INTERCEPTOR_ORDER
     */
    int SAGA_ACTION_INTERCEPTOR_ORDER = Integer.MIN_VALUE + 1000;

    /**
     * the constant DEFAULT_DISTRIBUTED_LOCK_EXPIRE
     */
    int DEFAULT_DISTRIBUTED_LOCK_EXPIRE = 10000;

    /**
     * the constant DEFAULT_COMMON_FENCE_CLEAN_PERIOD
     */
    int DEFAULT_COMMON_FENCE_CLEAN_PERIOD = 1;
    /**
     * the constant DEFAULT_COMMON_FENCE_LOG_TABLE_NAME
     */
    String DEFAULT_COMMON_FENCE_LOG_TABLE_NAME = "tcc_fence_log";
    /**
     * the constant COMMON_FENCE_BEAN_NAME
     */
    String COMMON_FENCE_BEAN_NAME = "tccFenceConfig";

    /**
     * the constant DEFAULT_RPC_RM_REQUEST_TIMEOUT
     */
    long DEFAULT_RPC_RM_REQUEST_TIMEOUT = Duration.ofSeconds(15).toMillis();

    /**
     * the constant DEFAULT_RPC_TM_REQUEST_TIMEOUT
     */
    long DEFAULT_RPC_TM_REQUEST_TIMEOUT = Duration.ofSeconds(30).toMillis();

    /**
     * the constant DEFAULT_RPC_TC_REQUEST_TIMEOUT
     */
    long DEFAULT_RPC_TC_REQUEST_TIMEOUT = Duration.ofSeconds(15).toMillis();

    /**
     * the constant DEFAULT_APPLICATION_DATA_SIZE_LIMIT
     */
    int DEFAULT_APPLICATION_DATA_SIZE_LIMIT = 64000;

    /**
     * the constant DEFAULT_XAER_NOTA_RETRY_TIMEOUT
     */
    int DEFAULT_XAER_NOTA_RETRY_TIMEOUT = 60000;

    /**
     * the constant DEFAULT_XA_BRANCH_EXECUTION_TIMEOUT
     */
    int DEFAULT_XA_BRANCH_EXECUTION_TIMEOUT = 60000;

    /**
     * the constant DEFAULT_XA_TWO_PHASE_WAIT_TIMEOUT
     */
    int DEFAULT_XA_CONNECTION_TWO_PHASE_HOLD_TIMEOUT = 10000;

    /**
     * the constant DEFAULT_SERVER_RAFT_ELECTION_TIMEOUT_MS
     */
    int DEFAULT_SERVER_RAFT_ELECTION_TIMEOUT_MS = 1000;
    /**
     * the constant DEFAULT_COMMITING_RETRY_PERIOD
     */
    int DEFAULT_COMMITING_RETRY_PERIOD = 1000;

    /**
     * the constant DEFAULT_ASYNC_COMMITTING_RETRY_PERIOD
     */
    int DEFAULT_ASYNC_COMMITTING_RETRY_PERIOD = 1000;

    /**
     * the constant DEFAULT_ROLLBACKING_RETRY_PERIOD
     */
    int DEFAULT_ROLLBACKING_RETRY_PERIOD = 1000;

    /**
     * the constant DEFAULT_END_STATUS_RETRY_PERIOD
     */
    int DEFAULT_END_STATUS_RETRY_PERIOD = 30 * 1000;

    /**
     * the constant DEFAULT_TIMEOUT_RETRY_PERIOD
     */
    int DEFAULT_TIMEOUT_RETRY_PERIOD = 1000;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_ENABLE.
     */
    boolean DEFAULT_RECOVERY_PIPELINE_ENABLE = false;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_PUSH_ENABLE.
     */
    boolean DEFAULT_RECOVERY_PIPELINE_PUSH_ENABLE = false;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_QUEUE_CAPACITY.
     */
    int DEFAULT_RECOVERY_PIPELINE_QUEUE_CAPACITY = 10000;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_RPC_POOL_SIZE.
     */
    int DEFAULT_RECOVERY_PIPELINE_RPC_POOL_SIZE = 16;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_MAX_CONCURRENT_PER_RM.
     */
    int DEFAULT_RECOVERY_PIPELINE_MAX_CONCURRENT_PER_RM = 4;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_CLEANER_BATCH_SIZE.
     */
    int DEFAULT_RECOVERY_PIPELINE_CLEANER_BATCH_SIZE = 100;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_CLEANER_FLUSH_INTERVAL_MS.
     */
    long DEFAULT_RECOVERY_PIPELINE_CLEANER_FLUSH_INTERVAL_MS = 50L;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_CLEANER_BUFFER_CAPACITY.
     */
    int DEFAULT_RECOVERY_PIPELINE_CLEANER_BUFFER_CAPACITY = 10000;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_DB_MAX_CONCURRENCY.
     */
    int DEFAULT_RECOVERY_PIPELINE_DB_MAX_CONCURRENCY = 8;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_INFLIGHT_LEASE_MS.
     */
    long DEFAULT_RECOVERY_PIPELINE_INFLIGHT_LEASE_MS = 30000L;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_SCAN_QUIET_WINDOW_MS.
     */
    long DEFAULT_RECOVERY_PIPELINE_SCAN_QUIET_WINDOW_MS = 2000L;

    /**
     * The constant DEFAULT_RECOVERY_PIPELINE_SCAN_MAX_PAGES_PER_TICK.
     */
    int DEFAULT_RECOVERY_PIPELINE_SCAN_MAX_PAGES_PER_TICK = 50;

    /**
     * the constant DEFAULT_UNDO_LOG_DELETE_PERIOD
     */
    long DEFAULT_UNDO_LOG_DELETE_PERIOD = 24 * 60 * 60 * 1000;

    /**
     * the constant DEFAULT_SERVICE_SESSION_RELOAD_READ_SIZE
     */
    int DEFAULT_SERVICE_SESSION_RELOAD_READ_SIZE = 100;

    /**
     * the constant DEFAULT_PROMETHEUS_PORT
     */
    int DEFAULT_PROMETHEUS_PORT = 9898;

    /**
     * the const DEFAULT_METRICS_ENABLED
     */
    boolean DEFAULT_METRICS_ENABLED = true;

    /**
     * the const DEFAULT_METRICS_REGISTRY_TYPE
     */
    String DEFAULT_METRICS_REGISTRY_TYPE = "compact";

    /**
     * the const DEFAULT_METRICS_EXPORTER_LIST
     */
    String DEFAULT_METRICS_EXPORTER_LIST = "prometheus";

    /**
     * the const DEFAULT_MAX_COMMIT_RETRY_TIMEOUT
     */
    long DEFAULT_MAX_COMMIT_RETRY_TIMEOUT = -1L;

    /**
     * the const DEFAULT_MAX_ROLLBACK_RETRY_TIMEOUT
     */
    long DEFAULT_MAX_ROLLBACK_RETRY_TIMEOUT = -1L;

    /**
     * The constant DEFAULT_ROLLBACK_FAILED_UNLOCK_ENABLE.
     */
    boolean DEFAULT_ROLLBACK_FAILED_UNLOCK_ENABLE = false;

    /**
     * DEFAULT_DISTRIBUTED_LOCK_EXPIRE_TIME
     */
    long DEFAULT_DISTRIBUTED_LOCK_EXPIRE_TIME = 10000;

    /**
     * DEFAULT_ENABLE_BRANCH_ASYNC_REMOVE
     */
    boolean DEFAULT_ENABLE_BRANCH_ASYNC_REMOVE = false;

    /**
     * The constant DEFAULT_DB_MAX_CONN.
     */
    int DEFAULT_DB_MAX_CONN = 100;

    /**
     * The constant DEFAULT_DB_MIN_CONN.
     */
    int DEFAULT_DB_MIN_CONN = 10;

    /**
     * The constant DEFAULT_REDIS_MAX_IDLE.
     */
    int DEFAULT_REDIS_MAX_IDLE = 100;

    /**
     * The constant DEFAULT_REDIS_MAX_TOTAL.
     */
    int DEFAULT_REDIS_MAX_TOTAL = 100;

    /**
     * The constant DEFAULT_REDIS_MIN_IDLE.
     */
    int DEFAULT_REDIS_MIN_IDLE = 10;

    /**
     * The constant DEFAULT_QUERY_LIMIT.
     */
    int DEFAULT_QUERY_LIMIT = 1000;

    /**
     * Default druid location in classpath
     */
    String DRUID_LOCATION = "lib/sqlparser/druid.jar";

    /**
     * The constant DEFAULT_ROCKET_MQ_MSG_TIMEOUT.
     */
    int DEFAULT_ROCKET_MQ_MSG_TIMEOUT = 60 * 1000;

    long DEFAULT_DB_DRUID_TIME_BETWEEN_EVICTION_RUNS_MILLIS = 120000;
    long DEFAULT_DB_DRUID_MIN_EVICTABLE_TIME_MILLIS = 300000;
    boolean DEFAULT_DB_DRUID_TEST_WHILE_IDLE = true;
    boolean DEFAULT_DB_DRUID_TEST_ON_BORROW = false;
    boolean DEFAULT_DB_DRUID_KEEP_ALIVE = false;

    long DEFAULT_DB_HIKARI_IDLE_TIMEOUT = 600000L;
    long DEFAULT_DB_HIKARI_KEEPALIVE_TIME = 120000L;
    long DEFAULT_DB_HIKARI_MAX_LIFE_TIME = 1800000L;
    long DEFAULT_DB_HIKARI_VALIDATION_TIMEOUT = 5000L;

    long DEFAULT_DB_DBCP_TIME_BETWEEN_EVICTION_RUNS_MILLIS = 120000;
    long DEFAULT_DB_DBCP_MIN_EVICTABLE_TIME_MILLIS = 300000;
    boolean DEFAULT_DB_DBCP_TEST_WHILE_IDLE = true;
    boolean DEFAULT_DB_DBCP_TEST_ON_BORROW = false;

    /**
     * The constant DEFAULT_RATE_LIMIT_ENABLE.
     */
    boolean DEFAULT_RATE_LIMIT_ENABLE = false;

    /**
     * The constant DEFAULT_RAFT_SSL_ENABLED.
     */
    boolean DEFAULT_RAFT_SSL_ENABLED = false;

    List<String> DEFAULT_XSS_KEYWORDS = Arrays.asList(
            "<script>",
            "</script>",
            "javascript:",
            "vbscript:",
            "data:",
            "expression(",
            "onerror",
            "onload",
            "onclick",
            "onmouseover",
            "onfocus",
            "onblur",
            "onmouseenter",
            "onmouseleave",
            "onkeydown",
            "onkeyup",
            "onchange",
            "<iframe>",
            "<img>",
            "<svg>",
            "<embed>",
            "<object>",
            "<style>",
            "<link>");
}
