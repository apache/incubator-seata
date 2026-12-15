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
package org.apache.seata.saga.engine.db;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/** An H2-backed refund participant used by the Saga recovery tests. */
public class IdempotentRefundService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public IdempotentRefundService(DataSource database) {
        jdbc = new JdbcTemplate(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void initialize() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS refund_receipt (refund_key VARCHAR(100) PRIMARY KEY,"
                + " payment_no VARCHAR(100) NOT NULL, account_id VARCHAR(100) NOT NULL,"
                + " amount INTEGER NOT NULL CHECK (amount > 0))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS refund_credit (refund_key VARCHAR(100) NOT NULL"
                + " REFERENCES refund_receipt(refund_key), account_id VARCHAR(100) NOT NULL, amount INTEGER NOT NULL)");
    }

    public boolean refund(String refundKey, String paymentNo, String accountId, int amount) {
        if (refundKey == null
                || refundKey.trim().isEmpty()
                || paymentNo == null
                || paymentNo.trim().isEmpty()
                || accountId == null
                || accountId.trim().isEmpty()
                || amount <= 0) {
            throw new IllegalArgumentException(
                    "A refund requires a key, a payment number, an account and a positive amount");
        }
        try {
            transaction.execute(status -> {
                jdbc.update(
                        "INSERT INTO refund_receipt (refund_key, payment_no, account_id, amount) VALUES (?, ?, ?, ?)",
                        refundKey,
                        paymentNo,
                        accountId,
                        amount);
                jdbc.update(
                        "INSERT INTO refund_credit (refund_key, account_id, amount) VALUES (?, ?, ?)",
                        refundKey,
                        accountId,
                        amount);
                return null;
            });
        } catch (DuplicateKeyException duplicate) {
            // The caller may have a snapshot from before the winning refund committed.
            int matching = transaction.execute(status -> jdbc.queryForObject(
                    "SELECT COUNT(*) FROM refund_receipt WHERE refund_key = ? AND payment_no = ?"
                            + " AND account_id = ? AND amount = ?",
                    Integer.class,
                    refundKey,
                    paymentNo,
                    accountId,
                    amount));
            if (matching == 0) {
                throw new IllegalArgumentException("Refund key was already used with different parameters", duplicate);
            }
        }
        return true;
    }

    public int balance(String accountId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM refund_credit WHERE account_id = ?", Integer.class, accountId);
    }

    public int receiptCount(String refundKey) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM refund_receipt WHERE refund_key = ?", Integer.class, refundKey);
    }
}
