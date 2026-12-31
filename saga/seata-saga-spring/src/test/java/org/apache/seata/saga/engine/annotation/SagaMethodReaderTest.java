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
package org.apache.seata.saga.engine.annotation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.apache.seata.saga.engine.annotation.SagaMethodReader.END;
import static org.apache.seata.saga.engine.annotation.SagaMethodReader.ROLLBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaMethodReaderTest {
    @Test
    void terminalRollbackAndSharedReturnAreBothResolved() throws Exception {
        List<SagaMethodReader.Call> calls = read("rollbackOnly");
        assertEquals(1, calls.size());
        assertChoice(calls.get(0), END, ROLLBACK);

        calls = read("rollbackElse");
        assertEquals(2, calls.size());
        assertChoice(calls.get(0), 1, ROLLBACK);
        assertEquals("create", calls.get(1).method);
        assertEquals(END, calls.get(1).next);
    }

    @Test
    void oppositeGuardFormsSelectTheSameActionsWithoutFallingThrough() throws Exception {
        for (String name : new String[] {"alternateCard", "alternateCardElse"}) {
            List<SagaMethodReader.Call> calls = read(name);
            assertEquals(3, calls.size());
            SagaMethodReader.Call payment = calls.get(0);
            assertTrue(payment.guarded);
            assertEquals("create", calls.get(payment.next).method);
            assertEquals("requestCard", calls.get(payment.whenFalse).method);
            assertEquals(END, calls.get(1).next);
            assertEquals(END, calls.get(2).next);
        }
    }

    @Test
    void independentGuardsMayFollowOneAnother() throws Exception {
        List<SagaMethodReader.Call> calls = read("twoGuards");
        assertEquals(3, calls.size());
        assertChoice(calls.get(0), 1, END);
        assertChoice(calls.get(1), 2, ROLLBACK);
        assertEquals(END, calls.get(2).next);
    }

    @Test
    void branchArmsConvergeAtExactlyOneBusinessContinuation() throws Exception {
        List<SagaMethodReader.Call> calls = read("sharedTail");
        assertEquals(4, calls.size());
        assertChoice(calls.get(0), 1, 2);
        assertEquals("reserve", calls.get(1).method);
        assertEquals("requestCard", calls.get(2).method);
        assertEquals("create", calls.get(3).method);
        assertEquals(3, calls.get(1).next);
        assertEquals(3, calls.get(2).next);
        assertEquals(END, calls.get(3).next);
    }

    @Test
    void shortCircuitGuardsAgreeWithDeMorganAndKeepTheEarlyReturn() throws Exception {
        for (String name : new String[] {"compoundAnd", "compoundOr"}) {
            List<SagaMethodReader.Call> calls = read(name);
            assertEquals(3, calls.size());
            assertChoice(calls.get(0), 1, END);
            assertChoice(calls.get(1), 2, END);
            assertEquals("create", calls.get(2).method);
            assertEquals(END, calls.get(2).next);
        }
    }

    @Test
    void theBoundedConditionAndItsBodyHaveDifferentLogIdentitiesOnEachVisit() throws Exception {
        List<SagaMethodReader.Call> calls = read("dynamic");
        assertEquals(5, calls.size());
        assertChoice(calls.get(0), 1, END);
        assertTrue(calls.get(0).loopTest);
        assertEquals(2, calls.get(1).next);
        assertChoice(calls.get(2), 3, END);
        assertTrue(calls.get(2).loopTest);
        assertEquals(4, calls.get(3).next);
        assertTrue(calls.get(4).iterationLimit());
    }

    @Test
    void loopExitsMergeWhenTheCounterIsNoLongerNeeded() throws Exception {
        List<SagaMethodReader.Call> calls = read("counted");
        assertEquals(7, calls.size());
        for (int i = 0; i < 3; i++) {
            assertChoice(calls.get(2 * i), 6, 2 * i + 1);
            assertEquals(2 * i + 2, calls.get(2 * i + 1).next);
        }
        assertEquals("create", calls.get(6).method);
    }

    @Test
    void largeCounterConstantsAndInclusiveBoundsKeepBothEndpoints() throws Exception {
        List<SagaMethodReader.Call> calls = read("boundedRange");
        String[] expected = {"reserve", "requestCard", "reserve", "requestCard", "create"};
        assertEquals(expected.length, calls.size());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], calls.get(i).method);
            assertEquals(i + 1 == expected.length ? END : i + 1, calls.get(i).next);
        }
    }

    @Test
    void confirmedPaymentAndCallbackShareTheSameContinuation() throws Exception {
        List<SagaMethodReader.Call> calls = read("payment");
        assertEquals(4, calls.size());
        assertChoice(calls.get(0), 3, 1);
        assertEquals("requestCard", calls.get(1).method);
        assertTrue(calls.get(2).awaitPayment());
        assertEquals(3, calls.get(2).next);
        assertEquals("create", calls.get(3).method);
    }

    @Test
    void rejectUnsupportedControlFlowAndLookalikeMarkers() {
        assertUnsupported("continueAfterRollback", "fakeMarker", "unbounded", "tooLarge", "negativeBound");
        assertUnsupported("catchPaymentFailure", "deferredRollback", "switchOnStatus", "excessiveLocalWork");
    }

    @Test
    void rejectConditionsThatWouldLoseTheOriginalPaymentOutcome() {
        assertUnsupported("comparePaymentEnum", "checkForNull", "interpretStatusCode", "inspectReceipt");
    }

    @Test
    void rejectReplacedRequestsAndMethodsWithoutAnAction() {
        assertUnsupported("copiedRequest", "fixedRequest", "newRequest", "nullRequest", "empty");
        assertThrows(
                IllegalArgumentException.class,
                () -> SagaMethodReader.read(Service.class.getMethod("create", String.class)));
    }

    private static void assertUnsupported(String... names) {
        for (String name : names) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> read(name), name);
            assertTrue(failure.getMessage().contains("Unsupported @Saga"), name);
        }
    }

    private static void assertChoice(SagaMethodReader.Call call, int whenTrue, int whenFalse) {
        assertTrue(call.guarded);
        assertEquals(whenTrue, call.next);
        assertEquals(whenFalse, call.whenFalse);
    }

    private static List<SagaMethodReader.Call> read(String name) throws NoSuchMethodException {
        return SagaMethodReader.read(Checkout.class.getDeclaredMethod(name, String.class));
    }

    interface Service {
        boolean reserve(String id);

        boolean pay(String id);

        PaymentResult attempt(String id);

        int status(String id);

        String receipt(String id);

        void create(String id);

        void requestCard(String id);
    }

    static class Checkout {
        private final Service service;

        Checkout(Service service) {
            this.service = service;
        }

        void rollbackOnly(String id) {
            if (!service.pay(id)) {
                SagaFlow.rollback();
            }
        }

        void rollbackElse(String id) {
            if (!service.pay(id)) {
                SagaFlow.rollback();
            } else {
                service.create(id);
            }
        }

        void alternateCard(String id) {
            if (!service.pay(id)) {
                service.requestCard(id);
                return;
            }
            service.create(id);
        }

        void alternateCardElse(String id) {
            if (service.pay(id)) {
                service.create(id);
            } else {
                service.requestCard(id);
            }
        }

        void twoGuards(String id) {
            if (!service.reserve(id)) {
                return;
            }
            if (!service.pay(id)) {
                SagaFlow.rollback();
                return;
            }
            service.create(id);
        }

        void continueAfterRollback(String id) {
            if (!service.pay(id)) {
                SagaFlow.rollback();
            }
            service.create(id);
        }

        void sharedTail(String id) {
            if (service.pay(id)) {
                service.reserve(id);
            } else {
                service.requestCard(id);
            }
            service.create(id);
        }

        void compoundAnd(String id) {
            if (service.reserve(id) && service.pay(id)) {
                service.create(id);
            }
        }

        void compoundOr(String id) {
            if (!service.reserve(id) || !service.pay(id)) {
                return;
            }
            service.create(id);
        }

        @Saga(name = "dynamic", version = "1", maxIterations = 2)
        void dynamic(String id) {
            while (service.reserve(id)) {
                service.create(id);
            }
        }

        void counted(String id) {
            int i = 0;
            while (i++ < 3) {
                if (service.pay(id)) {
                    break;
                }
                service.requestCard(id);
            }
            service.create(id);
        }

        void payment(String id) {
            if (!service.attempt(id).isPaid()) {
                service.requestCard(id);
                SagaFlow.awaitPayment();
            }
            service.create(id);
        }

        void boundedRange(String id) {
            for (int i = 40_000; i <= 40_002; i++) {
                if (i != 40_001) {
                    service.reserve(id);
                }
                if (i >= 40_001) {
                    service.requestCard(id);
                }
            }
            service.create(id);
        }

        void excessiveLocalWork(String id) {
            // Bounding the number of service calls alone cannot bound the work at startup.
            int i = 0;
            while (i < 100_000) {
                i++;
            }
            service.create(id);
        }

        void catchPaymentFailure(String id) {
            try {
                service.pay(id);
            } catch (RuntimeException ex) {
                service.requestCard(id);
            }
        }

        void deferredRollback(String id) {
            Runnable undo = SagaFlow::rollback;
            undo.run();
        }

        void switchOnStatus(String id) {
            switch (service.status(id)) {
                case 200:
                    service.create(id);
                    break;
                case 402:
                    service.requestCard(id);
                    break;
                default:
                    SagaFlow.rollback();
            }
        }

        void comparePaymentEnum(String id) {
            if (service.attempt(id) == PaymentResult.PAID) {
                service.create(id);
            }
        }

        void checkForNull(String id) {
            if (service.receipt(id) != null) {
                service.create(id);
            }
        }

        void interpretStatusCode(String id) {
            if (service.status(id) == 0) {
                service.create(id);
            }
        }

        void inspectReceipt(String id) {
            if (service.receipt(id).isEmpty()) {
                service.requestCard(id);
            }
        }

        void copiedRequest(String id) {
            String copy = id;
            service.create(copy);
        }

        void fixedRequest(String id) {
            service.create("other");
        }

        void newRequest(String id) {
            service.create(new String(id));
        }

        void nullRequest(String id) {
            service.create(null);
        }

        void empty(String id) {}

        void unbounded(String id) {
            for (; ; ) {
                service.create(id);
            }
        }

        void tooLarge(String id) {
            for (int i = 0; i < 10000; i++) {
                service.create(id);
            }
        }

        @Saga(name = "invalid", version = "1", maxIterations = -1)
        void negativeBound(String id) {
            service.create(id);
        }

        void fakeMarker(String id) {
            if (!service.pay(id)) {
                rollback();
            }
        }

        static void rollback() {}
    }
}
