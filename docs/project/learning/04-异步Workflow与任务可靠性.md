# 04｜异步 Workflow、状态机与 Agent 完成门槛

前置：01 和 03。目标：解释 Java 后端如何承载不可预测的长任务，而不把 Agent 改成固定工作流。

## 1. 为什么异步是任务语义，不只是加 @Async【必须掌握】

模型请求可能持续几十秒，Docker 测试还要等待。用户提交后需要立刻获得 ID，再独立查询状态、结果和证据。如果只把方法放到另一个线程，却没有任务身份、状态、拒绝和重启策略，就无法说明服务是否真正接受了任务。

CodeGuard 用一个 ReviewWorkflow 管登记与排队，一个 ReviewJob 管状态，一个 ReviewSession 管运行中工具事实。没有引入消息队列或数据库。

`POST /reviews` 在输入校验、文件登记和入队后返回202；不是不做任何工作就返回。Git 完整分析和 Node/Docker 执行在后台。API 返回 Snapshot 包含 reviewId/state 等，响应中 CREATED 或 ANALYZING 都可能出现，取决于 worker 调度时序。

## 2. 状态机描述“审查进行到哪里”【必须掌握】

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> ANALYZING: worker开始
    ANALYZING --> VERIFYING: 等待或执行测试
    VERIFYING --> ANALYZING: 测试返回
    ANALYZING --> COMPLETED: 正式报告已发布
    CREATED --> FAILED: 队列拒绝或中断
    ANALYZING --> FAILED: 异常或超时
    VERIFYING --> FAILED: 异常或超时
```

同一任务可以反复进入 VERIFYING，也可以不测试直接完成。状态机不规定下一次必须查哪一文件；Pi/Qwen 决定调查路径，Java 根据工具执行管理生命周期。

[ReviewJob.move](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewJob.java) 校验状态边并保护终态：

```java
State previous = current.state();
if (previous.terminal()) { return false; }
```

例如任务已经 FAILED，测试线程晚回来，finally 调 analyzing 只返回 false，不能使失败任务“复活”。

`TEST_FAILED` 是验证结果，`FAILED` 是任务失败。前者可以为一份成功审查提供证据；后者意味着未完成可正式交付的审查流程。

## 3. 三个执行位置及等待关系【必须掌握】

当前默认：审查 worker 1个、等待队列2；测试 worker 1个、等待队列1；HTTP 请求由 Spring Web 服务线程处理。

```text
审查 worker
  └─ AgentProcess.waitFor(Node)
       └─ Node 等工具 HTTP 响应
            └─ HTTP 回调线程等 VerificationTasks 的 Future
                 └─ 独立测试 worker 执行 Docker 并返回
```

为什么没有循环等待？测试 worker 不把工作再提交给正在等 Node 的审查 worker，也不等待该审查任务完成。因此等待链有终点。

如果把 Docker 工作也排到只有一个 worker 的审查线程池，就会变成“审查 worker 等 Node，Node 等测试，测试等审查 worker 空闲”，形成线程饥饿死锁。

为什么查询还能响应？状态查询读取 `ReviewJob` 的 volatile 不可变 Snapshot，不获取 ReviewSession 的长工具锁。`ReviewSession.execute` 是任务级 synchronized，等待验证时同任务工具会串行，但其他状态查询不走这把锁。

不要说“系统完全不持锁等待”。实际持有 Session 锁；关键在于**谁需要这把锁以及等待依赖有没有环**。服务关闭使用单独 cancellationLock 和 volatile closed 发出取消，也不必先获取长工具锁。

## 4. 有界队列与提交幂等【必须掌握】

[ReviewWorkflow.submit](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewWorkflow.java)：

1. 规范化路径与 SHA，检查 requestId。
2. 在短 submissionLock 中查 requestIndex。
3. 同 requestId、同规范化输入，返回原任务。
4. 同 requestId、不同输入，409。
5. 新任务先写 job.json、登记索引，再提交 FutureTask。
6. AbortPolicy 拒绝时把该任务记 FAILED/QUEUE_FULL，返回429。

为什么短锁足够？一个服务实例对登记与 requestId 索引更新进行串行化，避免两个并发请求同时“查不到”。耗时的 Git、Node、Docker 不在这把锁里。数据目录另有 service.lock 防止两个服务同时使用。

**细节：** 队列满的任务也已登记；再次使用同 requestId 不会自动重排，它返回原失败任务。新的尝试应使用新 requestId。这里的幂等是“不重复创建同一请求”，不是失败自动重试机制。

测试复用是另一个维度：同 Session 将 testId 集合排序去重缓存。它不是跨任务的全局结果缓存，也不会在服务重启后恢复 Agent 的测试决策上下文。

## 5. JSON 持久化如何保持完成事实一致【必须掌握】

[JobStore.save](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/JobStore.java) 先写临时 JSON，再原子替换 job.json；ReviewJob 在成功保存后更新内存 Snapshot。读者看到的是完整快照，减少半写 JSON 和内存领先磁盘的问题。

报告发布顺序：

```text
submitReview 合法
  → candidate-report.json
  → Node 收到 accepted，Pi 原生钩子停止
  → Node 退出码0 + runtime_end.success=true + Java已接受候选
  → ReviewSession.publish：report.md，然后report.json
  → ReviewJob.complete：检查两文件及任务/Commit绑定
  → job.json=COMPLETED
```

[AgentProcess.run](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/AgentProcess.java) 中：

```java
} else if (!session.accepted()) {
    failure = "NO_VALID_SUBMISSION";
} else if (stats == null || !stats.path("success").asBoolean()) {
    failure = "RUNTIME_NOT_CONFIRMED";
} else {
    session.publish();
}
```

其前一分支已检查子进程非零退出。合法模型提交先是候选，不能直接作为最终完成；Node 退出0但没有合法提交也不算成功。

两个报告文件的替换不是跨文件事务。崩溃可能留下部分报告；但只有 `reportReady` 检查通过才置 COMPLETED，GET report 又仅允许 COMPLETED。可以解释为“以发布完成为状态门槛”，不要称完整数据库事务或绝对掉电可靠。

没有 Java 变更是例外：Java 发布 NO_JAVA_CHANGES，跳过 Node。这样的冒烟测试不能作为真实模型联调证据。

## 6. 预算、超时和取消【建议理解】

| 约束 | 当前服务默认与位置 |
|---|---|
| 模型请求 | 16，Node streamFn/finishTurn |
| 工具尝试 | 24，Node 事件计数；Java Session 也限制入口调用 |
| 运行中任务 | 240秒，从 ReviewJob.start 计时 |
| 单次模型请求 | 最多45秒，且不超过任务剩余时间 |
| 普通工具 HTTP | 最多4秒，验证工具最多200秒，均受剩余时间限制 |
| Runner 测试执行 | 最多120秒，另有创建/清理短超时 |

这些不是一个统一 Token 消费上限。每次模型输出上限2048，实际 input/output/cache usage 记录下来；不能把调用次数预算写成“Java 严格控制总 Token 预算”。

排队 CREATED 的时间不计入240秒运行预算；Git 准备在开始后同步执行，并不意味着所有内部操作都有可抢占的精准定时器。应描述为有界规模、截止时间检查与进程/测试取消配合，而非硬实时系统。

超时链路：Node AbortSignal/abort 终止模型等待；Java 等 Node 有截止时间并可杀自己启动的进程；Session.stop 阻止后续工具并中断当前验证等待；VerificationTasks.cancel(true) 通知测试 worker；Runner finally 清理容器。

取消不是瞬间生效。清理需要时间，记录会说明失败。后到结果不得让终态重返运行。

## 7. 重启做的是识别中断，不是续跑【必须掌握】

启动时 JobStore 扫描 job.json，重建 requestId 索引。CREATED/ANALYZING/VERIFYING 统一变 FAILED，原因 INTERRUPTED；已完成历史任务保持可查询。

[RecoveryCleanup.recover](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/RecoveryCleanup.java) 只处理有记录且能确认归属的资源：

- 容器：记录文件名、verificationId、reviewId、Target、容器名一致，再核对 Docker label。
- Node：PID、开始时间、node命令、脚本参数与 reviewId 标记均一致才终止；PID 会复用，不能只看数字。
- 不能确认就记录 UNCONFIRMED，不按 node 名称批量杀进程。

没有保存并恢复 Pi 内存消息状态，没有自动重新执行下一工具。用户需要重新审查时提交新 requestId。

本机既有记录不能证明所有操作系统都能成功读取 Node 参数；终审已披露 ABSENT/UNCONFIRMED 实证边界。部分终态清理失败也没有通用后台重试，不把它包装成企业级容灾。

## 8. API 与产物【建议理解】

| 接口 | 行为 |
|---|---|
| POST /reviews | 成功202；相同请求复用；冲突409；排队拒绝429 |
| GET /reviews/{id} | 当前/历史 Snapshot |
| GET /reviews/{id}/report | COMPLETED 才提供正式报告；否则409 |
| GET /reviews/{id}/evidence/{evidenceId} | 任务目录内证据 |
| GET /reviews/{id}/verifications/{verificationId} | 已保存验证记录 |
| POST /internal/reviews/{id}/tools/{name} | Node 内部回调，不是任意工具执行服务 |

全部沿用本机 token。典型目录含 job.json、snapshot、evidence、verifications、agent/tool/workflow Trace、candidate-report、正式 report、runtime-stats；失败时还可有 failure/recovery 记录。具体文件有无取决于执行到哪一步。

## 9. 练习、测试与面试要点

最值得读的测试：

- [ReviewWorkflowTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewWorkflowTest.java)：并发相同请求、队列满、隔离、查询、超时。
- [ReviewJobTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewJobTest.java)：终态与发布门槛。
- [VerificationTasksTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/VerificationTasksTest.java)：独立测试线程、VERIFYING、晚到结果。
- [RecoveryCleanupTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/RecoveryCleanupTest.java) 与 [Docker 恢复测试](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/RecoveryCleanupDockerTest.java)：归属和清理。
- [M5 真实 HTTP 验证](C:/Users/skydusty/work/xm/docs/traces/m5/live-validation.json)：与受控单测分开阅读。

**练习：** 在 `concurrentSameVerificationUsesOneTestWorkerAndKeepsStatusQueryable` 中找出“只运行一次”与“查询不阻塞”的断言；画出它们分别依赖哪把锁、哪个线程。

三个追问：

1. **为什么不用 Redis/MQ？** 单机低并发、无需跨机消费；有界队列加文件记录满足目标，代价是不做自动续跑与高可用。
2. **模型说完成为什么不够？** 合法候选、进程与 Runtime 成功、正式文件发布是不同层的事实。
3. **为什么测试失败仍完成？** 任务完成表示已交付审查，测试结果描述目标代码，两者不能混用。

学完能画出等待图和发布顺序，比背 ThreadPoolExecutor 七个参数更能说明你理解这个项目。

