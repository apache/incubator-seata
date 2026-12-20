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

# 用 Java 编排一个 Spring Saga

最简单的顺序流程可以直接在业务方法上标注 `@Saga`。需要显式控制步骤和重试规则时，可以[用 Builder 定义流程](#先运行下单示例)。两个入口和已有 JSON 流程共用 Seata 状态机引擎。

## 用三个业务注解复用下单代码

在提供 `StateMachineEngine` 的 Spring 配置上启用一次 `@EnableSagaOrchestration`。示例的注解和 [SagaFlow](src/main/java/org/apache/seata/saga/engine/annotation/SagaFlow.java) 均来自 `org.apache.seata.saga.engine.annotation`。原有 `@CompensationBusinessAction` 仍走原来的分支处理逻辑。

库存服务负责预留与释放。账户服务负责确认本次支付结果和按订单退款。能保证 `false` 一定没有扣款的服务可继续返回 `boolean`。如果渠道还可能处于处理中，使用 [PaymentResult](src/main/java/org/apache/seata/saga/engine/annotation/PaymentResult.java) 明确区分三种结果。

```java
// InventoryService
@SagaStep(compensate = "release")
public void reserve(String id) {
    stock.reserve(id);
}

// AccountService，refund(String) 按订单查找实际入账的支付流水
@SagaStep(compensate = "refund")
public PaymentResult pay(String id) {
    return gateway.charge(id); // PAID、DECLINED 或 UNKNOWN
}
```

### 用 if 决定拒付后做什么

下面两条流程复用同一支付方法。三个服务通过构造器注入，`orders.create` 和 `orders.requestAnotherCard` 都是接收订单号、返回 `void` 的公开 `@SagaStep` 方法。

```java
@Saga(name = "OrderSaga", version = "3")
public void placeOrder(String id) {
    inventoryService.reserve(id);
    if (!accountService.pay(id).isPaid()) {
        SagaFlow.rollback();
        return;
    }
    orders.create(id);
}

@Saga(name = "OfferAnotherCard", version = "2", requestAsBusinessKey = true)
public void offerAnotherCard(String id) {
    inventoryService.reserve(id);
    if (!accountService.pay(id).isPaid()) {
        orders.requestAnotherCard(id);
        SagaFlow.awaitPayment();
    }
    orders.create(id);
}
```

`SagaFlow.rollback()` 结束当前路径，逆序撤销已成功且绑定补偿的步骤。其后还有建单代码时需要写 `return`。拒付的支付步骤记为 `false / FA`，不会退款。换卡流程的建单代码只写一次，首卡成功和换卡成功都执行它。若 `PaymentResult` 的拒付路径仅记录日志就能到达成功出口，启动时会拒绝该定义。拒付后可以显式回滚、再次支付或等待新支付。单独的提前返回仍会走失败出口。

| 支付结果 | 引擎执行的动作 | 流程状态 / 补偿状态 |
| --- | --- | --- |
| 首卡支付成功 | 预留 → 支付 → 建单 | `SU` / 无 |
| 普通订单明确拒付 | 预留 → 支付 → 释放库存 | `UN` / `SU` |
| 换卡订单明确拒付 | 预留 → 支付 → 提示换卡 → 持久化等待 | `WA` / 无 |
| 支付返回 `UNKNOWN`、空值或抛异常 | 保留库存，停在原支付步骤，等待查账 | `UN` / 无 |
| 换卡支付确认成功 | 从等待步骤之后建单 | `SU` / 无 |
| 换卡支付明确拒付 | 释放库存，不退款 | `UN` / `SU` |

### 保存等待标识和处理回调

`awaitPayment()` 要求实现 [PaymentLogStore](../seata-saga-engine-store/src/main/java/org/apache/seata/saga/engine/store/PaymentLogStore.java) 的数据库日志，例如 `DbAndReportTcStateLogStore`。步骤和流程都写入 `WA`，释放执行线程。通过 Spring 代理调用时，只有正向成功且没有补偿才正常返回。其他情况从 `SagaExecutionException.getInstance()` 取得实例。

示例中的 `requestAsBusinessKey = true` 在执行第一个动作之前就保存订单号。它要求有状态日志，入口参数为租户内唯一的非空白字符串，长度最多 48。使用标准表结构时，相同租户和业务键不能插入第二个实例。即使调用方没来得及接收等待结果，也能通过业务键查回流程。若写入实例后、第一步开始前中断，等实例执行权超时后调用 `engine.forward(instanceId, null)`。数据库会同时核对执行权和插入步骤，过期线程不能再次预留库存。

应用在发起支付或提示换卡前保存渠道流水与订单、支付尝试的关系。核实通知签名、租户、订单、金额、币种和支付流水后，按原流程版本定位对应步骤。示例中只有一次换卡等待，下面的代码仅适用于已经核实属于这次换卡的通知。通知先于等待日志到达时，应用需持久化通知并在日志可见后重试。不要把旧流水绑定到最近的等待步骤。

```java
StateMachineInstance stored = engine.getStateMachineConfig().getStateLogStore()
        .getStateMachineInstanceByBusinessKey(orderId, tenantId);
String instanceId = stored.getId();
String stepId = stored.getStateList().stream()
        .filter(step -> "SagaFlow.awaitPayment".equals(step.getName()))
        .findFirst().orElseThrow(IllegalStateException::new).getId();
StateMachineInstance updated =
        SagaFlow.resumePayment(engine, instanceId, stepId, PaymentResult.PAID);
```

- 首次支付结果未知时，用原支付步骤的 ID 提交查账结论。确认已扣款就继续建单，确认未扣款才走原来的拒付分支。进入换卡等待后使用新的等待步骤 ID。普通动作也可能是 `UN`，不能只凭整机状态认定需要查账。
- 通知为 `UNKNOWN` 时保持原状。数据库按实例、步骤和未决状态做条件更新。相同结果重投不重复建单，矛盾结果或错误步骤会被拒绝。若结果入库后、后继派发前退出，可用同一通知或 `forward` 接续。已经取得执行权的实例需要等操作超时后才能接管。恢复节点须注册原版本定义。
- 对未决支付，`forward`、`skipAndForward` 不能替代回调，手工补偿也会被拒绝。接入 TC 时等待期间上报 `CommitRetrying`。等待步骤沿明确的 `PaymentResult.DECLINED` 路径复用支付步骤的退款方法，换卡成功后再撤销订单只退已入账的那笔。不能从一般布尔条件推断退款方法，存在歧义时启动失败。
- 老版本只有提示和 `return` 的流程仍按原定义结束。要开始等待，请升级流程版本并使用 `awaitPayment()`。回调入口是 Java 方法，渠道接入、支付流水关联、超时查单和业务幂等由应用负责。经过一定时间无法证明未扣款。

### 为什么重启后还能找到未执行的步骤

Spring 初始化 Bean 时，[方法读取器](src/main/java/org/apache/seata/saga/engine/annotation/SagaMethodReader.java)读取编排方法的字节码，[编译器](src/main/java/org/apache/seata/saga/engine/annotation/SagaMethodCompiler.java)把服务、分支目标和补偿关系交给 Builder。启动时不会试跑业务。运行时代理只启动状态机，避免再执行一遍方法体。

显式分支编译成 [Choice 节点](../seata-saga-engine/src/main/java/org/apache/seata/saga/engine/pcext/BooleanChoiceState.java)，两条路径都从上一步的原始返回值选路。重启时重新注册相同版本的定义，用已保存的扣款记录继续。调用方传入的上下文参数不能修改判断结果。已完成的扣款缺少返回值，或者返回值与步骤状态不一致时，拒绝恢复。只有替代路径到达成功出口，整机才把这个正常返回的 `false` 视为已处理。

### 适用范围与旧写法

- 入口是非 final Spring 编排类上的 public、非 final、同步 `void` 方法，接收一个引用类型的请求。步骤必须直接调用注入字段的公开方法，原样传入同一请求。普通动作和补偿支持 `void`、`boolean`、`Boolean`。条件可使用 `boolean`、自动拆箱的 `Boolean` 和 `PaymentResult.isPaid()`。空值停止执行，避免进入拒付分支。
- 支持提前返回、嵌套 `if/else`、短路 `&&` / `||`、取反及分支后的公共步骤。重复调用同一个动作时，每个调用点都有独立的步骤名与补偿记录。
- 可静态计算的局部 `int` 计数循环会在启动时展开，支持与整数常量比较、自增自减、`break` 和 `continue`。依赖服务结果的 `while` 和 `do/while` 使用 `@Saga(name = "Check", version = "1", maxIterations = 5)` 显式限制循环头访问次数，包含条件求值。达到上限后仍允许只读本地计数器的最后一次退出判断。超限前停止，记为 `UN`，不执行下一次条件或后续业务。展开后最多 256 个动作。详见[控制流对照测试](src/test/java/org/apache/seata/saga/engine/annotation/SagaMethodControlFlowTest.java)。
- 参数转换、未标注的步骤、异步方法、无法证明有界且未设上限的循环会在启动时拒绝。编排类已有代理或能识别的同类内部调用也会被拒绝。反射、手动创建对象和某些工厂初始化代码仍可能绕过代理。
- `@SagaStep(onFalse = Outcome.REJECTED_AND_COMPENSATE)` 可用于忽略返回值或仅提前返回的代码。若只写 `if (!pay(id)) return;`，且没有指定 `onFalse`，则按未确认处理。需要回滚时写 `SagaFlow.rollback()`。同一方法需要被多个流程复用时，去掉服务上的 `onFalse`，分别写出各自的分支。把旧的补偿规则与换卡分支混用会在启动时报错。
- 直接使用 Builder 时，`.branch(account::deduct, "create", "card")` 选择后续步骤。用 `.next(SagaBuilder.SUCCESS)` 结束某条路径，或用 `SagaBuilder.ROLLBACK` 作为分支目标。动作契约或流程结构改变时务必发布新版本，保留仍有未完成实例的旧定义。

### 扣款落账后进程中断

如果只写了步骤开始日志，重启后既可能还没扣款，也可能已经扣了 100 元。此时日志中只有 `RU`。注解默认拒绝 `forward` 重放这个动作。返回结果为 `UN` 时采用相同保护。使用 `PaymentResult` 时，先核对渠道流水。对进程中断留下的 `RU`，需等实例和服务调用都超时，才能通过 `resumePayment` 提交已经核实的结果。

仅当账户服务**按同一业务键原子去重、重复调用能返回可信结果，且业务允许再次调用**时，才声明 `@SagaStep(idempotent = true)`。它允许恢复重放，不会创建唯一键，也不会主动调度重试。补偿方法仍需自行保证幂等。恢复及补偿时不允许用 `replaceParams` 覆盖保存的 `sagaRequest`。

[进程中断测试](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/AnnotatedSagaProcessCrashTest.java)在独立 JVM 内将扣款提交到 H2 文件库后直接终止进程，父进程重新打开数据库并调用 `forward`。测试将实例心跳回拨至超时阈值之前，并把测试环境的服务调用超时设为零，不改动步骤日志。以下均为同一订单。

| 中断点及约定 | 扣款调用总次数 | 实际落账笔数 | 恢复行为 |
| --- | ---: | ---: | --- |
| 已落账，未写成功日志，默认注解 | 1 | 1 | 拒绝重放，不建单 |
| 同一中断点，允许重放且账户有唯一键 | 2 | 1 | 拿到原扣款成功结果后建单 |
| 同一中断点，错误声明幂等且账户无去重 | 2 | 2 | 重复扣款，流程仍显示成功 |
| 扣款成功日志已提交，建单尚未调度 | 1 | 1 | 直接建单 |
| 拒付日志已提交，普通流程未选路 | 1 | 0 | 只释放库存 |
| 拒付日志已提交，旧版提示流程未选路 | 1 | 0 | 只发出换卡请求 |
| 已落账，`PaymentResult` 步骤只写了开始日志 | 1 | 1 | 查账确认后仅建单 |
| 新版流程已写换卡等待日志 | 1 | 首卡 0，换卡 1 | 恢复保持等待，外部支付后重复通知只建单一次 |

### 复现正确性测试

[支付回调测试](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/AnnotatedSagaPaymentTest.java)用两个 Spring 容器共享 H2，覆盖并发通知、支付超时查账、确认后丢失调度、跨主机时钟差、旧执行线程失去执行权和退款中断。

[同一订单对照测试](src/test/java/org/apache/seata/saga/engine/annotation/OrderSagaParityTest.java)将[七节点 JSON](src/test/resources/annotation/order_saga.json)与注解编排分别运行，核对库存、余额、调用顺序和状态。[恢复测试](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/AnnotatedSagaRecoveryTest.java)在 H2 写入步骤结果后丢弃下一次调度，再重建 Spring 容器。先确认运行中的实例不会被立即接管，再只调整实例更新时间模拟超时，检查付款成功后仅建单、明确拒付后仅释放库存或提示换卡、未确认时按声明决定能否重放。还覆盖异常回滚决定、退款中断、请求替换和旧日志信息不足的情况。

```bash
mvn -pl test-suite/test-new-version -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=OrderSagaParityTest,SagaMethod*Test,AnnotatedSaga*Test,StateLogStoreRecoveryTest,FailEndStateHandlerTest' test
```

## 先运行下单示例

在仓库根目录运行以下命令。测试使用本地 Spring 容器，无需启动 Seata Server 或准备 JSON 文件。

```bash
mvn -pl saga/seata-saga-spring -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=OrderSagaTest,SagaBuilderTest test
```

[OrderSagaTest](src/test/java/org/apache/seata/saga/engine/builder/OrderSagaTest.java) 包括完整的引擎配置、业务动作和构造器注入。可以修改 `actions.timeouts`，观察同一订单的扣款次数和后续动作。

## 启动时定义，收到请求后执行

假设应用已配置 `StateMachineEngine`，三个服务都接收 `Order`。库存和建单方法返回 `void`。扣款和退款方法返回 `boolean`。本例中扣款返回 `false` 能确定没有扣钱，下单流程要求归还库存。退款返回 `false` 只表示未获确认。只有在支付服务按订单号保证幂等时，才配置示例中的超时重试。

在现有配置类中声明工厂和流程两个 Bean。只使用 Java 流程时，可在 `DefaultStateMachineConfig` 上调用 `setResources(new String[0])` 关闭 JSON 扫描。

```java
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import org.apache.seata.saga.engine.StateMachineEngine;
import org.apache.seata.saga.engine.builder.Outcome;
import org.apache.seata.saga.engine.builder.Saga;
import org.apache.seata.saga.engine.builder.SagaFactory;
import org.apache.seata.saga.statelang.domain.StateMachineInstance;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;

@Configuration
class OrderSagaConfig {
    @Bean
    SagaFactory sagaFactory(StateMachineEngine engine) {
        return new SagaFactory(engine);
    }

    @Bean
    Saga<Order> orderSaga(SagaFactory factory, InventoryService inventory,
                          AccountService account, OrderService orders) {
        return factory.create("order", Order.class)
                .version("2")
                .step("stock")
                    .actionVoid(inventory::deduct)
                    .compensateVoid(inventory::restore)
                .step("pay")
                    .actionWithOutcome(account::pay, paid ->
                            paid ? Outcome.SUCCEEDED : Outcome.REJECTED_AND_COMPENSATE)
                    .retry(TimeoutException.class, 2, Duration.ofSeconds(1))
                    .rollbackOn(InsufficientBalanceException.class)
                    .compensate(account::refund, Boolean.TRUE::equals)
                .step("create")
                    .actionVoid(orders::create)
                    .rollbackOn(OrderRejectedException.class)
                .build();
    }
}

@Service
class Checkout {
    private final Saga<Order> orders;

    Checkout(Saga<Order> orders) {
        this.orders = orders;
    }

    StateMachineInstance place(Order order) {
        return orders.execute(order.getId(), order);
    }
}
```

`build()` 只校验和注册流程。运行时可用 `execute(order)`，也可以像上面一样传入字符串业务键。多个 Bean 的泛型相同时，用 Spring 的 `@Qualifier` 选择新请求使用的版本。

## 按方法返回类型选择入口

| 业务签名 | 正向动作 | 补偿动作 |
| --- | --- | --- |
| `void method(Order order)` | `actionVoid(method)` | `compensateVoid(method)` |
| `R method(Order order)` | `action(method, success)` 或 `actionWithOutcome(method, classify)` | `compensate(method, success)` |

- [SagaVoidAction](src/main/java/org/apache/seata/saga/engine/builder/SagaVoidAction.java) 以正常返回表示完成，步骤没有输出。Java 允许把有返回值的方法引用传给 `void` 接口，误用这两个入口会丢弃返回值。
- [SagaAction](src/main/java/org/apache/seata/saga/engine/builder/SagaAction.java) 保留业务返回值。用 `action` 或 `compensate` 时，第二个参数是成功条件。例如 `.action(account::isBlocked, blocked -> !blocked)` 允许 `false` 通过。未满足成功条件时，当前步骤记为 `UN`。
- `actionWithOutcome` 的第二个参数把一次正常返回解释成一个 [Outcome](src/main/java/org/apache/seata/saga/engine/builder/Outcome.java)。`SUCCEEDED` 继续执行。仅在当前动作确定没有生效且需要撤销此前动作时选择 `REJECTED_AND_COMPENSATE`。当前步骤记为 `FA`，自身不参与补偿。`UNKNOWN` 记为 `UN`，停止本次执行。
- 两种判断都只执行一次，可以接收 `null`。判断函数应当无副作用。判断抛出运行时异常或返回空结论时保留原始输出，步骤记为 `UN`，停止本次执行。只有业务方法抛出的异常会进入该步骤的 `retry` 和 `rollbackOn`。
- 运行中可以用 `StateInstance.getOutputParams()` 读取步骤原始输出。

## 看实际调用和状态

| 场景 | 动作顺序 |
| --- | --- |
| 正常下单 | 扣库存 → 扣款 → 建单 |
| 扣款前两次超时，第三次成功 | 扣库存 → 扣款三次 → 建单 |
| 示例渠道的扣款返回 `false`，确认没有扣款 | 扣库存 → 扣款 → 还库存，保留 `false`，不退款、不建单 |
| 另一渠道的扣款返回 `false`，结果未确认 | 扣库存 → 扣款，保留 `false`，本次不还库存、不退款、不建单 |
| 余额不足，抛出 `InsufficientBalanceException` | 扣库存 → 扣款被拒 → 还库存 |
| 已扣款，明确没有建单 | 扣库存 → 扣款 → 建单被拒 → 退款 → 还库存 |
| 三次扣款都超时 | 停在扣款，结果未知。当前调用不建单、不自动退款 |
| 建单被拒，退款返回 `false` 或超时 | 停在退款，补偿结果未知，留待恢复 |

- 检查 `getStatus()` 和 `getCompensationStatus()`。正向成功为 `SU`。补偿为 `SU` 表示撤销已成功，订单没有成功创建。`UN` 表示结果未知，排查和恢复时保留 `getId()`。
- `retry` 的次数指首次执行后的额外尝试次数，沿用引擎的重试间隔算法。等待期间线程被中断时停止重试。为扣款和退款等操作设计稳定的业务幂等键，传递业务键本身不能保证只执行一次。
- `rollbackOn` 只用于**确定当前动作没有生效**的异常。命中后，按相反顺序补偿之前已成功且声明了补偿的动作。请将超时和明确拒绝分开处理。

若另一渠道的 `false` 只表示暂未收到支付确认，改用下面的规则，并为新契约发布新版本。原有的 `.action(account::pay, Boolean.TRUE::equals)` 也能表达这条规则。

```java
.actionWithOutcome(account::pay, paid -> paid ? Outcome.SUCCEEDED : Outcome.UNKNOWN)
```

## 版本和恢复

[Builder](src/main/java/org/apache/seata/saga/engine/builder/SagaBuilder.java) 直接构建 Seata 状态机节点，并把方法引用绑定在节点上。定义只注册到当前引擎，不生成流程 JSON，也不把 lambda 写入定义表。租户、流程名和版本共同决定稳定的定义 ID。同一引擎重复注册同一版本会失败。

配置数据库执行日志后，请求数据仍用 JSON 保存。每个步骤按声明的 `Order.class` 还原请求，使用可以序列化和还原的具体 DTO，并把请求视为只读。默认数据库日志仅保存输出数据，布尔值重读为布尔值，普通业务对象重读为字段映射。各调用点按图中的先后顺序恢复，避免随机 ID 和主机时钟差打乱补偿顺序。默认数据库异常序列化器为 Java 流程保存异常类型名、消息和堆栈，不保留自定义字段和完整异常链。步骤异常摘要还记录执行当时选中的补偿路由。遇到配置了 `rollbackOn` 的失败步骤且旧日志或自定义序列化器没有保留该决定时，恢复会停止，避免把普通连接失败误当成明确拒付。

升级时为变更后的流程创建新版本，保留仍有未完成实例的旧版本 Bean 和兼容的业务实现。每个可能接管恢复的节点都需要这些定义。重启后相同版本号下的代码变化无法自动识别。缺失原版本时，恢复会失败，不会切到新版本。

[H2 恢复测试](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/JavaSagaRecoveryTest.java) 重建 Spring 容器并保留执行日志。直接使用 Builder 时保留原有的正向重试行为，可为具体步骤设置 `.allowForwardRetry(false)` 禁止结果不确定时重放。注解入口默认禁止重放。若核实已经扣款且决定取消订单，可用 `engine.compensate(instanceId, null)` 逆序补偿。Java 流程一旦出现补偿记录，`forward` 和 `skipAndForward` 都不能重新进入正向流程。补偿未完成时应核对补偿结果并通过 `compensate` 继续。补偿已成功时返回原实例。

**普通 Builder 动作的 `Outcome.UNKNOWN` 只停止本次执行。** 当流程为 `UN` 且尚未补偿，接入 TC 的日志存储会上报 `CommitRetrying`。即使本地未配置 `retry`，协调器仍可能发起恢复。禁止重放会拦截业务调用，但协调器可能继续发起恢复请求。需要等待新支付时显式使用 `.step("wait").awaitPayment()`，需要退款时在等待步骤上绑定 `.compensateVoid(account::refund)`。

[TC 集成测试](../../test-suite/test-new-version/src/test/java/org/apache/seata/saga/engine/db/StateMachineDBTests.java) 在本地启动 Seata Server，检查 JSON 与 Java 定义共用同一引擎、库存和扣款分支注册，以及明确拒绝和未确认时的事务上报。可在仓库根目录运行恢复和 TC 测试。

```bash
mvn -pl test-suite/test-new-version -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=JavaSagaRecoveryTest,StateMachineDBTests#java*' test
```

本版支持同步调用、分支、有限循环和持久化支付等待。每步最多一条异常重试规则和一条异常回滚规则。暂未提供并行、子流程和步骤间的类型化输出映射。
