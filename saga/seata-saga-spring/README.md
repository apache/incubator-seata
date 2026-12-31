<!--
    Licensed to the Apache Software Foundation (ASF) under one or more
    contributor license agreements.  See the NOTICE file distributed with
    this work for additional information regarding copyright ownership.
    The ASF licenses this file to You under the Apache License, Version 2.0
    (the "License"); you may not use this file except in compliance with
    the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
-->

# Java Saga orchestration in Spring

Java and JSON workflows share Seata's state machine engine. Spring compiles annotated methods
at startup without invoking services. At runtime the proxy starts the engine once per call.

## Reserve stock and collect payment

Add `@EnableSagaOrchestration` to the configuration that provides your `StateMachineEngine`.
For callbacks, configure a database log implementing [PaymentLogStore](../seata-saga-engine-store/src/main/java/org/apache/seata/saga/engine/store/PaymentLogStore.java),
such as `DbAndReportTcStateLogStore`. Use the [Saga tables](../../script/client/saga/db).
Provide a Spring bean implementing `OrderService` and inject `Checkout` into the caller.

```java
import org.apache.seata.saga.engine.annotation.PaymentResult;
import org.apache.seata.saga.engine.annotation.Saga;
import org.apache.seata.saga.engine.annotation.SagaFlow;
import org.apache.seata.saga.engine.annotation.SagaStep;
import org.springframework.stereotype.Service;

interface OrderService {
    @SagaStep(compensate = "release") void reserve(String id);
    void release(String id);
    @SagaStep(compensate = "refund") PaymentResult pay(String id);
    void refund(String id);
    @SagaStep void requestAnotherCard(String id);
    @SagaStep void create(String id);
}

@Service
class Checkout {
    private final OrderService orders;

    Checkout(OrderService orders) { this.orders = orders; }

    @Saga(name = "CardCheckout", version = "1", requestAsBusinessKey = true)
    public void placeOrder(String id) {
        orders.reserve(id);
        if (!orders.pay(id).isPaid()) {
            orders.requestAnotherCard(id);
            SagaFlow.awaitPayment();
        }
        orders.create(id);
    }
}
```

- `PAID` continues directly to order creation. A later rollback refunds the confirmed charge.
- `DECLINED` means the provider confirmed there was no charge. The example keeps the reservation
  and persists a wait (`WA`) for a new attempt. A second decline releases stock without a refund.
  To cancel immediately, replace the two statements in the branch with `SagaFlow.rollback(); return;`.
  A `DECLINED` branch must roll back, try another payment or wait. Logging alone cannot resolve it.
- `UNKNOWN`, a null result or a payment exception leaves the original attempt unconfirmed (`UN`).
  Reconcile it before offering another payment. A timeout cannot establish a decline.

The proxy returns normally only after success without compensation. Otherwise, inspect both statuses
and the step history on `SagaExecutionException.getInstance()`. Waiting frees the execution thread.

## Deliver a verified payment result

The optional `requestAsBusinessKey` flag requires a state log and a nonblank `String` order ID
of at most 48 characters, unique within its tenant. The standard database schema rejects duplicates.
The engine logs this key before the first action. After a restart, look up the instance with
`getStateMachineInstanceByBusinessKey(orderId, tenantId)`. Record the instance ID and step instance ID
for each provider attempt. Use the original step to reconcile a charge and the wait step for a new card.
If the process exits after the key is stored but before the first step, call
`engine.forward(instanceId, null)` once the operation has timed out. The database checks ownership
before allowing either worker to insert the first step.
Persist early notifications for redelivery once linked. Verify the provider signature, tenant, order,
amount, currency and exact attempt before calling [resumePayment](src/main/java/org/apache/seata/saga/engine/annotation/SagaFlow.java).

```java
StateMachineInstance updated = SagaFlow.resumePayment(engine, instanceId, stepInstanceId, verifiedResult);
```

Redelivery can resume a lost dispatch once an existing operation claim has expired. The engine rejects conflicting results and leaves `UNKNOWN` pending.

## Build the same flow explicitly

Build once at startup with [SagaFactory](src/main/java/org/apache/seata/saga/engine/builder/SagaFactory.java). Call `checkout.execute(orderId, orderId)` with the business key and request.

```java
org.apache.seata.saga.engine.builder.Saga<String> checkout =
        new SagaFactory(engine).create("ExplicitCheckout", String.class).version("1")
                .step("stock").actionVoid(orders::reserve).compensateVoid(orders::release).allowForwardRetry(false)
                .step("pay").payment(id -> {
                    PaymentResult result = orders.pay(id);
                    return result == null || result == PaymentResult.UNKNOWN ? null : result.isPaid();
                }, "create", "prompt").compensateVoid(orders::refund)
                .step("prompt").actionVoid(orders::requestAnotherCard).allowForwardRetry(false)
                .step("wait").awaitPayment().compensateVoid(orders::refund)
                .step("create").actionVoid(orders::create).allowForwardRetry(false)
                .build();
```

## Compilation and recovery boundaries

- Call a public, non-final, synchronous `void` entry through its Spring proxy. Pass one unchanged
  reference argument to public steps on injected fields. Self-invocation bypasses the proxy.
  Supported conditions include `boolean`, unboxed `Boolean`, `PaymentResult.isPaid()`, negation and
  short-circuit `&&` and `||`. Use a boolean payment step only if `false` proves there was no charge.
  The bare boolean guard `if (!pay(id)) return;` defaults to `UN`.
- Branches can rejoin. Local integer counters can be unrolled at startup. For dynamic loops,
  `maxIterations` limits visits to each loop header, including service calls in the condition.
  A final local counter comparison may exit at the limit. Exceeding it stops execution as `UN`.
  Expansion is limited to 256 actions. Argument transformations and asynchronous steps are unsupported.
- Annotated actions reject uncertain replay by default. Use `@SagaStep(idempotent = true)` only
  for ordinary actions that deduplicate retries. Ordinary builder actions allow replay by default.
  Keep charges and refunds idempotent. Pending payments block replay, skipping and compensation.
- Definitions are local to each engine. Keep the original tenant, name, version and compatible
  service implementations on every recovery node. Publish a new version for changed workflows.
  Upgrade all workers to understand `WA` before enabling waits. With transaction coordinator (TC)
  reporting, a wait uses the existing `CommitRetrying` status. A TC retry leaves it pending.

See [control flow](src/test/java/org/apache/seata/saga/engine/annotation/SagaMethodControlFlowTest.java),
[callbacks](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/AnnotatedSagaPaymentTest.java),
[process crashes](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/AnnotatedSagaProcessCrashTest.java)
and [TC integration](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/StateMachineDBTests.java).
