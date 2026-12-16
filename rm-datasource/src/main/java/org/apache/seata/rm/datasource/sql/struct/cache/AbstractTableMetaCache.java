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
package org.apache.seata.rm.datasource.sql.struct.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.apache.seata.common.exception.ShouldNeverHappenException;
import org.apache.seata.common.util.StringUtils;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.sqlparser.struct.TableMeta;
import org.apache.seata.sqlparser.struct.TableMetaCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * The type Table meta cache.
 *
 */
public abstract class AbstractTableMetaCache implements TableMetaCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractTableMetaCache.class);

    private static final long CACHE_SIZE = 100000;

    private static final long EXPIRE_TIME = 900 * 1000;

    private static final Cache<String, TableMeta> TABLE_META_CACHE;

    static {
        try {
            TABLE_META_CACHE = Caffeine.newBuilder()
                    .maximumSize(CACHE_SIZE)
                    .expireAfterWrite(EXPIRE_TIME, TimeUnit.MILLISECONDS)
                    .softValues()
                    .build();
        } catch (Throwable t) {
            LOGGER.error("Build the `TABLE_META_CACHE` failed:", t);
            throw t;
        }
    }

    @Override
    public TableMeta getTableMeta(final Connection connection, final String tableName, String resourceId) {
        if (StringUtils.isNullOrEmpty(tableName)) {
            throw new IllegalArgumentException("TableMeta cannot be fetched without tableName");
        }

        final String resolvedTableName;
        try {
            resolvedTableName = resolveTableName(connection, tableName);
        } catch (SQLException e) {
            throw new ShouldNeverHappenException(
                    String.format("[xid:%s] Resolve table `%s` failed.", RootContext.getXID(), tableName), e);
        }

        final String key = getCacheKey(connection, resolvedTableName, resourceId);
        TableMeta tmeta = TABLE_META_CACHE.get(key, mappingFunction -> {
            try {
                return fetchSchema(connection, resolvedTableName);
            } catch (SQLException e) {
                LOGGER.error("get table meta of the table `{}` error: {}", resolvedTableName, e.getMessage(), e);
                return null;
            }
        });

        if (tmeta == null) {
            throw new ShouldNeverHappenException(String.format(
                    "[xid:%s] Get table meta failed," + " please check whether the table `%s` exists.",
                    RootContext.getXID(), tableName));
        }
        return tmeta;
    }

    @Override
    public void refresh(final Connection connection, String resourceId) {
        ConcurrentMap<String, TableMeta> tableMetaMap = TABLE_META_CACHE.asMap();
        for (Map.Entry<String, TableMeta> entry : tableMetaMap.entrySet()) {
            TableMeta meta = entry.getValue();
            String tableNameForKey = StringUtils.isBlank(meta.getOriginalTableName())
                    ? meta.getTableName()
                    : meta.getOriginalTableName();

            try {
                String resolvedTableName = resolveTableName(connection, tableNameForKey);
                String key = getCacheKey(connection, resolvedTableName, resourceId);
                if (entry.getKey().equals(key)) {
                    TableMeta tableMeta = fetchSchema(connection, resolvedTableName);
                    TABLE_META_CACHE.put(entry.getKey(), tableMeta);
                    if (!tableMeta.equals(entry.getValue())) {
                        LOGGER.info("table meta cache refreshed automatically, table meta changes detected.");
                    }
                }
            } catch (SQLException e) {
                LOGGER.error("get table meta error:{}", e.getMessage(), e);
            }
        }
    }

    /**
     * Resolve a table name before using it for both the cache key and metadata lookup.
     *
     * @param connection the connection
     * @param tableName the table name
     * @return resolved table name
     * @throws SQLException the SQL exception
     */
    protected String resolveTableName(Connection connection, String tableName) throws SQLException {
        return tableName;
    }

    /**
     * generate cache key
     *
     * @param connection the connection
     * @param tableName  the table name
     * @param resourceId the resource id
     * @return cache key
     */
    protected abstract String getCacheKey(Connection connection, String tableName, String resourceId);

    /**
     * get scheme from datasource and tableName
     *
     * @param connection the connection
     * @param tableName  the table name
     * @return table meta
     * @throws SQLException the sql exception
     */
    protected abstract TableMeta fetchSchema(Connection connection, String tableName) throws SQLException;
}
