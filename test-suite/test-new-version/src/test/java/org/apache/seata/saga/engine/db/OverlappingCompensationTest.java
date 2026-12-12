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
import org.springframework.context.support.ClassPathXmlApplicationContext;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class OverlappingCompensationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoversWhileEarlierRefundRepliesAreOutstanding(boolean secondAcknowledges) throws Exception {
        try (ClassPathXmlApplicationContext context = new ClassPathXmlApplicationContext()) {
            context.setConfigLocation("classpath:saga/spring/refund_recovery_test.xml");
            context.addBeanFactoryPostProcessor(factory ->
                    factory.getBeanDefinition("refundLedger").setBeanClassName(DelayedRefundService.class.getName()));
            context.refresh();
            StateMachineEngine engine = context.getBean(StateMachineEngine.class);
            DelayedRefundService ledger = context.getBean(DelayedRefundService.class);
            ledger.secondAcknowledges = secondAcknowledges;
            Map<String, Object> input = new HashMap<>();
            input.put("refundNo", "refund-42");
            input.put("paymentNo", "payment-42");
            input.put("accountId", "customer");
            input.put("amount", 100);
            String id = engine.startWithBusinessKey("refundRecovery", "tenant", "order-42", input)
                    .getId();
            ExecutorService callers = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = callers.submit(() -> engine.compensate(id, null));
                assertTrue(ledger.firstCommitted.await(10, TimeUnit.SECONDS));
                assertEquals(1, ledger.receiptCount("refund-42"));
                assertEquals(100, ledger.balance("customer"));
                awaitNextTimestamp();
                Future<?> second = callers.submit(() -> engine.compensate(id, null));
                assertTrue(ledger.secondEntered.await(10, TimeUnit.SECONDS));
                awaitNextTimestamp();
                assertEquals(ExecutionStatus.UN, engine.compensate(id, null).getCompensationStatus());
                awaitNextTimestamp();
                ledger.releaseFirst.countDown();
                first.get(10, TimeUnit.SECONDS);

                StateMachineInstance loaded = engine.reloadStateMachineInstance(id);
                StateInstance charge = loaded.getStateList().stream()
                        .filter(state -> "ChargePayment".equals(state.getName()))
                        .findFirst()
                        .get();
                String original = charge.getId();
                StateInstance a = loaded.getStateMap().get(original + "-1");
                StateInstance b = loaded.getStateMap().get(original + "-2");
                StateInstance c = loaded.getStateMap().get(original + "-3");
                assertEquals(ExecutionStatus.SU, a.getStatus());
                assertNull(b.getGmtEnd());
                assertEquals(ExecutionStatus.FA, c.getStatus());
                assertTrue(a.getGmtEnd().after(c.getGmtEnd()));
                assertEquals(c.getId(), charge.getCompensationState().getId());

                assertEquals(ExecutionStatus.SU, engine.compensate(id, null).getCompensationStatus());
                assertEquals(4, ledger.calls.get());
                awaitNextTimestamp();
                ledger.releaseSecond.countDown();
                second.get(10, TimeUnit.SECONDS);
                StateMachineInstance completed = engine.reloadStateMachineInstance(id);
                StateInstance latest = completed.getStateMap().get(original).getCompensationState();
                assertEquals(b.getId(), latest.getId());
                assertEquals(secondAcknowledges ? ExecutionStatus.SU : ExecutionStatus.FA, latest.getStatus());
                assertEquals(ExecutionStatus.SU, completed.getCompensationStatus());
                assertEquals(ExecutionStatus.SU, engine.compensate(id, null).getCompensationStatus());
                assertEquals(4, ledger.calls.get());
                assertEquals(1, ledger.receiptCount("refund-42"));
                assertEquals(100, ledger.balance("customer"));
            } finally {
                ledger.releaseFirst.countDown();
                ledger.releaseSecond.countDown();
                callers.shutdownNow();
                assertTrue(callers.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    // Saga stores millisecond timestamps. Cross a clock tick at each strictly ordered transition in this history.
    private static void awaitNextTimestamp() {
        long now = System.currentTimeMillis();
        await().pollDelay(0, TimeUnit.MILLISECONDS)
                .pollInterval(1, TimeUnit.MILLISECONDS)
                .atMost(5, TimeUnit.SECONDS)
                .until(() -> System.currentTimeMillis() > now);
    }

    public static class DelayedRefundService extends IdempotentRefundService {
        private boolean secondAcknowledges;
        private final AtomicInteger calls = new AtomicInteger();
        private final CountDownLatch firstCommitted = new CountDownLatch(1);
        private final CountDownLatch secondEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirst = new CountDownLatch(1);
        private final CountDownLatch releaseSecond = new CountDownLatch(1);

        public DelayedRefundService(DataSource database) {
            super(database);
        }

        public boolean charge(String refundNo, String paymentNo, String accountId, int amount) {
            return true;
        }

        @Override
        public boolean refund(String refundNo, String paymentNo, String accountId, int amount) {
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                super.refund(refundNo, paymentNo, accountId, amount);
                firstCommitted.countDown();
                awaitRelease(releaseFirst);
                return true;
            }
            if (attempt == 2) {
                secondEntered.countDown();
                awaitRelease(releaseSecond);
                return secondAcknowledges && super.refund(refundNo, paymentNo, accountId, amount);
            }
            return attempt != 3 && super.refund(refundNo, paymentNo, accountId, amount);
        }

        private static void awaitRelease(CountDownLatch release) {
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("Refund reply was never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
