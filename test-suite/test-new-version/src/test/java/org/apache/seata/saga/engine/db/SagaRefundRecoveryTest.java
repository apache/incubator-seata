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

import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.statelang.domain.ExecutionStatus;
import org.apache.seata.saga.statelang.domain.StateInstance;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class SagaRefundRecoveryTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoversAfterRestartWhetherTheFirstRefundCommitted(boolean committedBeforeTimeout) {
        EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("saga/sql/h2_init.sql")
                .build();
        String refundNo = UUID.randomUUID().toString();
        String paymentNo = UUID.randomUUID().toString();
        String accountId = "customer";
        int amount = 35;
        List<Object> expectedInput = Arrays.asList(refundNo, paymentNo, accountId, amount);
        try {
            String orderId;
            try (GenericApplicationContext first = openContext(database, TimedOutRefundService.class)) {
                TimedOutRefundService refunds = first.getBean(TimedOutRefundService.class);
                refunds.commitBeforeTimeout = committedBeforeTimeout;
                StateMachineEngine engine = first.getBean(StateMachineEngine.class);
                Map<String, Object> input = new HashMap<>();
                input.put("refundNo", refundNo);
                input.put("paymentNo", paymentNo);
                input.put("accountId", accountId);
                input.put("amount", amount);
                StateMachineInstance order = engine.startWithBusinessKey("refundRecovery", "tenant", "order", input);
                assertEquals(ExecutionStatus.SU, order.getStatus());
                assertEquals(expectedInput, order.getStateList().get(0).getInputParams());
                orderId = order.getId();
                assertEquals(
                        ExecutionStatus.UN, engine.compensate(orderId, null).getCompensationStatus());
                assertEquals(committedBeforeTimeout ? 1 : 0, refunds.receiptCount(refundNo));
                assertEquals(committedBeforeTimeout ? amount : 0, refunds.balance(accountId));
            }

            // The new engine and participant share only the database with the first application context.
            try (GenericApplicationContext restarted = openContext(database, RecordingRefundService.class)) {
                RecordingRefundService refunds = restarted.getBean(RecordingRefundService.class);
                StateMachineEngine engine = restarted.getBean(StateMachineEngine.class);
                StateMachineInstance stored = engine.reloadStateMachineInstance(orderId);
                StateInstance previousRefund = stored.getStateList().get(0).getCompensationState();
                assertEquals(ExecutionStatus.UN, previousRefund.getStatus());
                assertEquals(expectedInput, previousRefund.getInputParams());

                assertEquals(
                        ExecutionStatus.SU, engine.compensate(orderId, null).getCompensationStatus());
                assertEquals(Collections.singletonList(expectedInput), refunds.received);
                assertEquals(amount, refunds.balance(accountId));
                assertEquals(1, refunds.receiptCount(refundNo));

                assertEquals(
                        ExecutionStatus.SU, engine.compensate(orderId, null).getCompensationStatus());
                assertEquals(Collections.singletonList(expectedInput), refunds.received);
                assertEquals(amount, refunds.balance(accountId));
                assertEquals(1, refunds.receiptCount(refundNo));
            }
        } finally {
            database.shutdown();
        }
    }

    private static GenericApplicationContext openContext(DataSource database, Class<?> service) {
        GenericApplicationContext context = new GenericApplicationContext();
        new XmlBeanDefinitionReader(context).loadBeanDefinitions("classpath:saga/spring/refund_recovery_test.xml");
        context.removeBeanDefinition("dataSource");
        context.getBeanFactory().registerSingleton("dataSource", database);
        context.getBeanDefinition("refundLedger").setBeanClassName(service.getName());
        context.refresh();
        return context;
    }

    public static class TimedOutRefundService extends RecordingRefundService {

        private boolean commitBeforeTimeout;

        public TimedOutRefundService(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public boolean refund(String refundNo, String paymentNo, String accountId, int amount) {
            if (commitBeforeTimeout) {
                super.refund(refundNo, paymentNo, accountId, amount);
            }
            throw new IllegalStateException("No refund acknowledgement received");
        }
    }

    public static class RecordingRefundService extends IdempotentRefundService {

        private final List<List<Object>> received = new ArrayList<>();

        public RecordingRefundService(DataSource dataSource) {
            super(dataSource);
        }

        public boolean charge(String refundNo, String paymentNo, String accountId, int amount) {
            return true;
        }

        @Override
        public boolean refund(String refundNo, String paymentNo, String accountId, int amount) {
            received.add(Arrays.asList(refundNo, paymentNo, accountId, amount));
            return super.refund(refundNo, paymentNo, accountId, amount);
        }
    }
}
