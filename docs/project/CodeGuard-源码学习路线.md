# CodeGuard 源码学习路线

本路线基于 2026-11-11 实际源码，是交给技术导师的阅读地图，不是完整教材或题库。目标是能够独立解释系统、定位日志和复现实验，而不是背诵五条简历描述。

先阅读 [终审报告](./CodeGuard-项目终审报告.md) 的 P1、范围限制和评测结论，再使用 [亮点证据映射](./CodeGuard-简历亮点与证据映射.md) 检查自己是否理解了相应实现。代码能运行不代表已经掌握。

## 1. 先建立一张调用地图

用 C01 这一条已留存任务作为主线，不必先重跑付费模型：

1. 看 [C01 queried-job.json](../eval/results/ast-real/C01/agent/queried-job.json)、[states.json](../eval/results/ast-real/C01/states.json)，记下 reviewId 与两侧 SHA。
2. 看 [initial-context.json](../eval/results/ast-real/C01/agent/initial-context.json)，分清一次启动数据与后续 HTTP 工具回调。
3. 对照 [agent-trace.jsonl](../eval/results/ast-real/C01/agent/agent-trace.jsonl) 和 [tool-trace.jsonl](../eval/results/ast-real/C01/agent/tool-trace.jsonl)，以 callId 连接模型调用和 Java 执行。
4. 找到 runVerification 的 testId 和 verificationId，再看相应 `verifications/` 文件。
5. 从 [report.json](../eval/results/ast-real/C01/agent/report.json) 的 Evidence ID 回查 `evidence/`，核对 Commit、行号和片段。

应能画出：**API → Workflow → Node/Pi/Qwen → HTTP 工具 → Java 取证/测试 → 提交校验 → 正式报告 → 状态查询**。Agent 选择工具；Java 决定什么输入可执行、什么事实可引用、任务何时完成。

## 2. 阅读顺序与每阶段目标

### 阶段 A：请求入口、任务登记与异步边界

**先读：**

- [application.properties](../backend/src/main/resources/application.properties)、[CodeGuardApplication.java](../backend/src/main/java/io/codeguard/CodeGuardApplication.java)：loopback、本机 token、M4/M5 启动方式。
- [scripts/codeguard.ps1](../scripts/codeguard.ps1)：submit/status/report 三种实际请求。
- [ReviewJobController.java](../backend/src/main/java/io/codeguard/ReviewJobController.java)：POST 202、查询和报告门槛。
- [ReviewWorkflow.java](../backend/src/main/java/io/codeguard/ReviewWorkflow.java) 的 `submit`、`run`、`execute`：先追主路径，暂时不深挖关闭与恢复。

**必须掌握：** 提交线程做了什么、后台 worker 做了什么；requestId 与 reviewId 的区别；同输入幂等和冲突；为什么 queue full 返回明确拒绝而不是无限积压。

**配套测试：** `M5JobsHttpTest`、`ReviewWorkflowTest.concurrentSameRequestCreatesOneJobAndConflictingInputIsRejected`、`rejectsFullQueueWithoutExecutingTheRejectedJob`。

**学习检查：** 能顺着一次 POST 找到任务持久化与入队位置，并解释为什么用户不需要等待 Agent 完成。

### 阶段 B：Java 启动 Node 与 Pi 原生 Agent Loop

**再读：**

- [AgentProcess.java](../backend/src/main/java/io/codeguard/AgentProcess.java) 的 `run`：初始摘要、stdin、环境变量、日志、退出检查。
- [full-review-main.ts](../agent-runtime/src/full-review-main.ts)：启动数据读取与检查。
- [qwen.ts](../agent-runtime/src/qwen.ts)：Provider 注册、环境凭证、兼容项。
- [full-review.ts](../agent-runtime/src/full-review.ts) 的 `runFullReview`：`new Agent`、工具 execute、streamFn、事件订阅、`beforeToolCall`、`finishTurn`。
- [review-tools.ts](../agent-runtime/src/review-tools.ts)、[review-prompt.ts](../agent-runtime/src/review-prompt.ts)：工具 schema 与语义规则。

**必须掌握：** Tool Calling 不是直接执行模型文本；SDK 怎样把工具结果带原 callId 送回模型；项目为什么没有自写 while 循环；串行工具与模型同轮多个调用的关系；预算、截止时间和合法提交后的结束条件。

**了解即可：** 百炼兼容 API 的所有历史差异、Pi 流式协议解析内部实现。先会用锁定版本的实际类型定位，不必通读整个 SDK。

**配套测试/Trace：** `agent-runtime/test/full-review.test.mjs`、[M1 两轮真实探针](./traces/m4/m1-probe.jsonl)、C01 Agent Trace。分清 controlled 模型测试和真实 Qwen 证据。

**学习检查：** 能明确说出“Pi 提供什么，我写了什么”，并解释模型提前结束、工具预算耗尽、submitReview 被拒绝时发生什么。

### 阶段 C：HTTP 回调与任务内工具权限

**再读：**

- [java-tool.ts](../agent-runtime/src/java-tool.ts) 的 `requestReviewTool`：固定 loopback、token、超时、禁止重定向和错误返回。
- [ReviewToolsController.java](../backend/src/main/java/io/codeguard/ReviewToolsController.java)：M1/M2/当前任务分派及查询。
- [ReviewSession.java](../backend/src/main/java/io/codeguard/ReviewSession.java) 的 `execute`：白名单分派、计数、串行化、返回上限与审计。
- [M2Review.java](../backend/src/main/java/io/codeguard/M2Review.java) 的 `execute`：四种取证工具的实际参数检查。

**必须掌握：** 为什么工具参数不含 repoPath/其他 reviewId/任意命令；SDK schema 校验与 Java 校验为什么各有责任；token 不该进入 Prompt/日志；HTTP 请求超时不等于 Java 计算一定立即停止。

**配套测试：** `ReviewToolsHttpTest`、`M4ToolsHttpTest`、Node `java-tool.test.mjs`。先能区分 400、401、404、409 对应的业务含义。

**学习检查：** 能从 Trace 中定位一次参数错误，并判断是 SDK、HTTP 入口还是工具实现拒绝。

### 阶段 D：Commit 事实、Diff 行号与源码定位

**再读：**

- [GitReview.java](../backend/src/main/java/io/codeguard/GitReview.java) 的 `load`、`readTree`、`range`、`source`：commit/tree/blob、行差异、路径和快照。
- [M2Review.java](../backend/src/main/java/io/codeguard/M2Review.java) 的 `summary`、`diffEvidence`、`inspect`、`clip`。
- [JavaCodeIndex.java](../backend/src/main/java/io/codeguard/JavaCodeIndex.java) 的构造器、`locate`、`references`、`search`、`collectTests`。

**必须掌握：**

- 从 Git 对象读取与读当前工作区的差别；为什么不能 checkout 后直接相信文件。
- JGit 零基半开区间如何变成每个版本的一基闭区间；新增/删除时空侧怎样表示。
- 请求行必须落在方法范围才能得到 symbolId；从文件第 1 行读取不会自动找到变更方法。
- SymbolSolver 解析到声明签名才记 RESOLVED；同名同参量不能证明确定调用，只能是 CANDIDATE。
- 测试发现、测试已返回给 Agent、测试实际执行是三件事。

**了解即可：** Git pack 底层编码、JavaParser 全 AST 类型、所有泛型/重载解析细节。项目没有完整 classpath 或运行时调用图，不能强行解释未支持的精度。

**配套测试：** `M2ReviewTest`、`ContextModeTest`。重点跟踪工作区脏文件、方法范围、解析失败候选、裁剪行号和路径越界用例。对照 M2 真实 Trace 的方法 3–5 行及两个 RESOLVED 调用点。

**学习检查：** 能说明 M2 为什么成功得到调用点，而 M6 C03 为什么没继续走到这一步。

### 阶段 E：Evidence、Context 与报告事实

**再读：**

- [EvidenceStore.java](../backend/src/main/java/io/codeguard/EvidenceStore.java) 的 `begin`、`save`、`read`。
- `ReviewSession.initialSummary`、`readEvidence`、`registerChange`，以及 changeIds/codeIds/returnedTests/verificationIds 四组事实。
- `ReviewSession.submit`、`verification`、`publish` 与 [ReviewReport.java](../backend/src/main/java/io/codeguard/ReviewReport.java)。

**必须掌握：** Session 保存运行中状态；Evidence 是落盘且版本绑定的事实；模型上下文只含实际发送的消息与片段。磁盘存在一个源码文件不代表模型已读。报告需要验证证据来源/类型/任务，验证状态由实际记录派生，不能由模型自填。

还要理解候选报告与正式发布的区别：合法 submitReview 只是接受候选；Node 成功退出且 runtime 成功、未超时后才发布正式报告，任务才能完成。

**配套测试：** `ReviewSessionTest` 的伪造/跨任务/错种类证据、自填验证状态、迟到结果和候选超时；`AgentProcessTest` 的退出与发布门槛。

**已知问题必须会解释：** ID 校验不能证明语义相关性；`truncated=false` 不等于读完整文件。终审 P1 的 C02/FULL C04 是现实反例，不能把“Java 校验报告”讲成所有陈述都正确。

**学习检查：** 自己沿一个 finding 的全部证据和验证 ID 回查，并能指出哪些结论仍需人工判断。

### 阶段 F：受控测试与 Docker 安全边界

**再读：**

- `ReviewSession.verify`、`M2Review.verificationInput`：已发现 testId、证据引用、Target 绑定、排序去重与结果复用。
- [VerificationTasks.java](../backend/src/main/java/io/codeguard/VerificationTasks.java) 的 `run`。
- [VerificationRunner.java](../backend/src/main/java/io/codeguard/VerificationRunner.java) 的 `run`、`createCommand`、`command`、`cleanup`。
- [runner/run-tests.sh](../runner/run-tests.sh)、[runner/Dockerfile](../runner/Dockerfile)、[SurefireReports.java](../backend/src/main/java/io/codeguard/SurefireReports.java) 的 `parse`。

**必须掌握：** 为什么宿主不能运行不可信 POM；固定 argv 如何限制模型；只读快照与可写临时项目的区别；离线依赖为什么提前预热；非 root/断网/挂载/资源限制分别防什么；进程退出、双通道读取、超时和 finally 清理怎样配合。

结果分类必须能解释：实际选中测试执行且全部通过才是 PASSED；断言/error 是 TEST_FAILED；构建失败、依赖缺失、零测试是 INCONCLUSIVE；TIMEOUT 是时限观察。在线 Target 失败不是“测试已证明本次提交引入”。

**了解即可：** TAR 编码与 XML DOM 的逐行实现、Docker 内核隔离细节全集。必须知道不在宿主解压不可信 TAR、禁用 XXE 的原因；不要求自己重写通用安全解析器。

**配套测试/记录：** `VerificationSelectionTest`、`SurefireReportsTest`、`VerificationRunnerDockerTest`，对照 M3 正常/缺陷/隔离/超时的真实结果。

**学习检查：** 能解释为什么一个真实 TEST_FAILED 可以让审查任务 COMPLETED，而构建失败不能被宣传为发现业务 Bug。

### 阶段 G：状态机、并发、持久化与中断

**返回再读：**

- `ReviewWorkflow` 的构造器、`submit`、`run`、`close`：执行器、活动任务、requestId 索引与所有权锁。
- [ReviewJob.java](../backend/src/main/java/io/codeguard/ReviewJob.java)：状态快照、终态保护、保存顺序。
- [JobStore.java](../backend/src/main/java/io/codeguard/JobStore.java)：job.json、原子替换、历史加载、报告就绪校验。
- `VerificationTasks.run/close`、`ReviewSession.stop`、[RecoveryCleanup.java](../backend/src/main/java/io/codeguard/RecoveryCleanup.java) 的 `recover`。

**必须掌握：** 一个审查 worker 与一个测试 worker 的等待图；锁的持有范围与状态快照；有界队列和拒绝策略；同 requestId 的并发原子登记；先报告后 COMPLETED；任务终态不能被晚到结果改变。

重启不是继续推理：扫描未完成记录并记 FAILED/INTERRUPTED，保留证据并清理可确认资源。要知道为什么不能按 node.exe 名称或容器前缀批量杀，以及当前 Windows UNCONFIRMED 的实际含义。

**了解即可：** 不需要延伸分布式锁、共识、消息队列或通用重试平台。知道当前原子文件不是跨文件数据库事务、单实例锁是有意边界即可。

**配套测试/记录：** `ReviewWorkflowTest`、`ReviewJobTest`、`VerificationTasksTest`、`RecoveryCleanupTest`、`RecoveryCleanupDockerTest`；M5 完成/硬中断/晚请求记录。

**学习检查：** 画出取消时谁中断谁、谁负责 docker rm、什么时候释放数据目录锁，并说明 P2 清理失败重试缺口。

### 阶段 H：评测口径与可信项目表述

**最后读：**

- [eval/cases.json](../eval/cases.json)、[labels.json](../eval/labels.json)、[build.mjs](../eval/build.mjs)：固定提交、开发/评测划分与标签隔离。
- [baseline.mjs](../eval/baseline.mjs)、[run.mjs](../eval/run.mjs)：一次无工具请求与 M5 API 真 Agent。
- [metrics.mjs](../eval/metrics.mjs)、[summarize.mjs](../eval/summarize.mjs)、[judgments.json](../eval/judgments.json)：分母、N/A、语义复核与原始报告绑定。
- [Agent 评测报告](./CodeGuard-Agent评测报告.md)、终审的独立复算记录。

**必须掌握：** 为什么 C03 有 finding 仍严格漏检；为什么基线缺上下文的条件式猜测在 C04 计误报；基线和 Agent 的额外信息/预算差别；六例一次运行和 Codex 辅助判分的局限。

自己复算 `（62779-50304）/62779`，再同时查看 C04 的额外翻页、72.644 对 68.299 秒、所有 inspect 的 startLine=1。应能主动说出“只观察了窗口裁剪的成本差，没有证明 AST、质量或速度提升”。

**了解即可：** 不需要统计显著性框架、LLM 裁判或评测平台。知道本项目不足以给出全局准确率，保留失败、N/A 和缺失用量即可。

**学习检查：** 不看摘要，仅用某案标签、Git 内容、报告和验证记录解释它为何命中/漏检/误报；再让项目作者独立确认或修订判分，并留记录而非覆盖原始输出。

## 3. 必须掌握与了解即可的总边界

| 必须独立讲清 | 当前了解即可 |
|---|---|
| Java/Node/Pi/Qwen/Docker 的职责和一次完整往返 | Pi SSE 解析器与各 Provider 全部内部实现 |
| Git 提交一致性、Diff 坐标、AST 方法范围和候选引用 | Git pack 编码、完整编译器语义分析 |
| Evidence 来源校验与模型语义的区别 | 向量数据库、长期 Memory、多 Agent（本项目未用） |
| testId 选择、容器隔离、XML分类与清理 | 所有 Docker/内核安全细节、所有 Maven 插件兼容 |
| 双线程池等待图、幂等、原子发布、终态与重启中断 | 分布式高可用、队列中间件、复杂恢复引擎 |
| 六案结果、失败口径、19.9%的分母及混杂因素 | 论文级实验设计、统计平台 |

## 4. 交给导师的学习成果与顺序

建议按 **主链路 → 证据正确性 → 隔离执行 → 并发恢复 → 评测边界** 推进，而非按类名逐个背诵。每阶段完成一个小成果：

1. 自己画四条泳道和一条 C01 调用链，标出 reviewId/callId/evidenceId/verificationId。
2. 手工核对一个片段与 `git show`，解释 BASE/TARGET 行号与工作区隔离。
3. 阅读已有测试，解释一次受限/超时结果，辨别真实运行和测试替身。
4. 画线程等待图和状态转换图，解释硬中断后留下哪些文件。
5. 独立复核 C03 与 C04，给出不夸大能力的项目介绍。

上述成果可以在现有源码、日志和测试上完成，不要求新增功能。导师确认这些内容后，再决定是否编写更细的教材或做 P1 修复；本轮不展开。
