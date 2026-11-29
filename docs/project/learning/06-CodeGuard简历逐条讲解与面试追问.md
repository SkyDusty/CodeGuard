# CodeGuard 简历逐条讲解与面试追问手册

更新日期：2026-11-22。适用于已有 Java/Spring 基础、正在结合源码学习项目的作者。

**简历版本：本次对话的 CR 强化五条建议稿。** 以当前源码、P1 修复和 CR 新实验为准。C01 主线与 M6 数字仍是原历史记录，不回写成绩；新策略案例见 [07 专题](C:/Users/skydusty/work/xm/docs/learning/07-跨文件契约审查策略与真实案例.md)。下文用“我”是理解后的口述参考，不表示作者已独立完成所有编码。

阅读方式：先练口述，再打开每条的少量源码和证据。原理不熟时回看 [00 项目全景](C:/Users/skydusty/work/xm/docs/learning/00-项目全景与学习导航.md) 与 [01 Agent 主链路](C:/Users/skydusty/work/xm/docs/learning/01-Agent原理与系统主链路.md)。下面的回答是理解后的表达参考，不代表你已经亲自实现或掌握全部代码。

## 一、项目介绍：约 90 秒口述

> CodeGuard 是一个针对 Java Git 提交的代码审查与回归验证项目。用户提交本地仓库和两个 Commit，后端先固定版本、提取 Diff，再让 Agent 根据已有信息决定继续读哪些代码、找哪些测试，最后形成能回查证据的报告。
>
> 比如 C01 把金额门槛从大于等于 100 改成大于 100。历史运行里，Qwen 先要求读 Target 和 Base 源码，再搜索并读取已有测试，发现测试要求金额 100 仍符合条件，于是选择这个测试进行验证。Java 校验 testId 后，在断网、非 root 的 Docker 中运行 Target 测试，真实观察到一个断言失败。
>
> 这里 Qwen 负责判断下一步做什么，Pi 负责模型与工具之间的循环，Java 负责真实取证、受控执行和任务生命周期。模型提交的报告先成为候选，Java 核对证据和测试记录，确认 Node 正常结束后才正式发布。现在的版本还会由 Java 单独列出实际返回过的源码范围，避免把模型说的“完整审查”当成事实。
>
> 这个项目的价值是把风险判断接到可追溯的代码和运行观察上。旧 M6 的 C03 暴露了没有继续调查调用方的问题，后续增强了契约调查策略；C07 实际取得调用方容量约束并观察到测试失败，但 C09 仍出现误报。它只运行 Target 已有测试，不保证找全 Bug。主体编码由 Codex 协助完成，我正在结合源码和真实记录学习，可以沿具体调用链解释。

如果被问“你个人做了什么”，按自己实际完成的学习、复现或修改回答，不把上面的系统能力改写成“全部独立开发”。尚未亲自验证的内容可以说“现有记录显示，我已经核对到……”，以后做完练习再更新。

## 二、逐条拆解简历

### 1. 跨文件契约审查

**当前建议简历原文**

> 基于 Pi/Qwen 原生 Agent Loop 接入六个结构化工具，按需调查默认值、空值处理等变更及调用方保护逻辑，以触发条件、预期行为、实际影响与不确定性组织风险依据。

**这句话承诺什么？** 六工具可供自主选择，新策略引导调查调用方与反证，finding 需四字段 rationale。Java 校验结构与事实引用，不证明每次调查充分或语义正确。不是固定六步，也不是自研 Agent 算法。

**场景、方案与取舍。** C01 的 Diff 能提示边界变化，但单看 Diff 不知道已有测试的断言。Java 先给有界初始摘要；Qwen 选择读取、搜索和验证，Pi 将工具结果加入消息历史后继续请求模型。选择 Pi 可以复用循环、消息与调用协议，代价是 Java 外还要维护 TypeScript 构建和 Node 进程。

**30–60 秒口述**

> 我把自主决策和执行边界分开。Qwen 根据证据选工具，Pi 管原生循环，Java 管真实取证和测试。新的契约策略引导它检查变更怎样影响调用方，以及是否有参数覆盖或判空等保护。例如 C07 默认槽位2改4，Agent 搜到三件批次必须适配十槽容量的契约，再选择已有测试观察到失败。结论用四字段依据组织，合法提交先存候选；C09 仍误报，说明结构化与证据回查不保证判断正确。

**递进追问**

1. **谁选择工具，代码在哪里体现？** `toolsForStrategy(strategy.version).map(...)` 只注册定义与执行回调，不按数组顺序执行。模型产生工具调用，Pi 调度 `execute`；Java 不替模型排调查步骤。六工具是 `getChangeSummary / inspectCode / findReferences / searchEvidence / runVerification / submitReview`。
2. **工具结果怎么影响下一轮？** 回调把 Java JSON 放进 Pi 的文本 `content`，SDK 关联调用 ID、加入消息上下文并请求模型。Java 不手拼下一轮 Chat 消息；Qwen 不直接访问本机 HTTP。
3. **提交了为什么还不算完成？** Java 校验提交并保存候选；Runtime 用 `finishTurn` 结束，后续调用也会被拒绝。`AgentProcess` 还检查 Node 退出码、合法候选和成功统计，发布时检查截止时间，之后 Workflow 才进入 COMPLETED。

**最值得读的三个入口**

| 源码入口 | 沿着什么看 |
|---|---|
| [full-review.ts](C:/Users/skydusty/work/xm/agent-runtime/src/full-review.ts) · `runFullReview` | `new Agent`、工具回调、`beforeToolCall`、`finishTurn`；分清 SDK 循环和项目约束。 |
| [java-tool.ts](C:/Users/skydusty/work/xm/agent-runtime/src/java-tool.ts) · `requestReviewTool` | 固定 loopback HTTP，传 `{callId,args}`，本机 token 放请求头，响应交回 Pi。 |
| [AgentProcess.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/AgentProcess.java) · `run` | 每任务一个 Node；stdin 只传一次启动数据，工具结果走 HTTP；退出确认后发布。 |

**最贴切的证据：** [C01 Java 工具 Trace](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/tool-trace.jsonl) 与 [Pi Trace](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/agent-trace.jsonl) 能按 callId 对应，证明真实调用与返回。六次调用依次为 inspect Target、inspect Base、search TESTS、inspect 测试、runVerification、submitReview；没有 findReferences。这是历史真实模型运行，不是异常测试替身。

**CR 新增证据：** [reviewStrategy](C:/Users/skydusty/work/xm/agent-runtime/src/review-prompt.ts)、[toolsForStrategy](C:/Users/skydusty/work/xm/agent-runtime/src/review-tools.ts) 与 [C07 Trace](C:/Users/skydusty/work/xm/eval/contract/results/frozen-live/6-contract-v1/runs/C07/agent/tool-trace.jsonl) 支撑“契约调查与结构化依据”。真实路径经历无效 symbolId 被拒绝后 SOURCE 回退，不能说稳定完成 AST 调用链追踪。

**措辞修正：** “自研 Agent 推理循环，自动发现全部风险”替换为“复用 Pi 原生循环，让模型在受控工具内自主取证与选择验证”。C01 不能证明所有工具或所有探索能力都有效。

### 2. Context Engineering 与证据回溯

**当前建议简历原文**

> 基于 JGit 提交树、JavaParser / SymbolSolver 实现方法定位与有限引用查询，按需裁剪源码；通过 Evidence ID 绑定 Commit、路径和行号，由 Java 核验报告引用并生成实际读取范围。

**这句话承诺什么？** 能获取指定版本的片段，按位置定位方法，提供有限引用查询并保存来源。没有承诺全量调用图、向量 RAG、长期记忆或复杂压缩。

**场景、方案与取舍。** 用户工作区可能有未提交修改，直接读磁盘会与 Diff 不一致，因此源码来自两棵提交树。全仓库输入太大，就让模型按需请求方法或行窗口；但窗口缩小后，模型可能遗漏必要的调用方，C03 正是代价。Evidence Store 保存原片段，报告和后续查询不必依赖模型复述。

**30–60 秒口述**

> 我把上下文理解为给模型当前判断所需的信息。Java 从 Commit 取 Diff，inspectCode 再按请求行定位方法或返回行窗口，并限制返回规模。证据保存提交、文件、行号和片段，用 ID 回查。P1 修复解决了另一个问题：片段真实，不代表模型描述的覆盖范围真实。现在 Java 把 Diff 和 inspectCode 读取分开统计，列出文件总行数及实际范围；模型的覆盖自述放到未核实说明中。它能证明返回过什么，不能证明模型已经理解了什么。

**递进追问**

1. **AST 定位和文本搜索有什么区别？** `JavaCodeIndex.locate` 用 AST 的方法声明范围包住请求行；落在方法外就不产生方法定位。`references` 比较可解析的限定签名，标 RESOLVED；无法可靠解析、但同名同参数数量的调用只标 CANDIDATE。不是完整动态调用图。
2. **`truncated=false` 能说明读完文件吗？** 不能，只表示请求窗口/方法没有被再次裁剪。C02 返回 1–20 行、文件共 63 行，仍是局部。完整文件需要同一版本的实际返回范围无缺口覆盖全部完整行，末行只有前缀也不能算完整。
3. **28 个 Evidence 都有效，结论就可信了吗？** 有效证明来源与版本可回查，不证明片段支持风险描述。P1 进一步核实读取范围，也没有增加语义裁判。风险机制与严重程度仍需人工复核。

**最值得读的三个入口**

| 源码入口 | 沿着什么看 |
|---|---|
| [M2Review.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/M2Review.java) · `inspect / clip` | 定位后选范围，再裁剪并保存；返回总行数、范围及完整性元数据。 |
| [JavaCodeIndex.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/JavaCodeIndex.java) · `locate / references` | 方法定位条件和 RESOLVED/CANDIDATE 的区别。 |
| [ReviewReport.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewReport.java) · `CodeCoverage.from / markdown` | 同版本读取范围合并、末行前缀排除，以及事实与分析分区。 |

**最贴切的证据：** [P1 重放摘要](C:/Users/skydusty/work/xm/docs/traces/p1-fix/replay-summary.json) 显示 C02 为 `1–20 / 63，completeFile=false`；FULL_FILE C04 的 CustomerProfileService 没有 inspect 记录，因此没有 codeCoverage 项。对应 [ReviewCoverageTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewCoverageTest.java) 前两项测试重放历史工具参数。这是确定性修复验证，未重新运行 Qwen 或测试容器，不能用它更新历史检出率。

**措辞修正：** “AST 优化使 Token 降低 19.9%”替换为“实现方法/行窗口按需取证与证据回溯；三案历史对照观察到累计输入 Token 差异”。百分比的限定见第三部分，默认不放一页简历。

### 3. Harness 与受控测试

**当前建议简历原文**

> 将当前任务已发现的 testId 映射为固定 Maven 命令，在断网、非 root、资源受限的 Docker 中离线执行 Target 测试，结合 Surefire XML 与退出码区分通过、测试失败、超时和验证受限。

**这句话承诺什么？** 模型只能请求授权的业务动作，执行参数由程序构造；测试结果有确定的分类依据。Harness 是围绕 Agent 的执行控制，不是另一个模型。

**场景、方案与取舍。** C01 要运行折扣测试，模型只传 testId、验证假设和证据 ID。Java 要求 testId 已由当前任务 TESTS 检索返回，再映射到 Target 测试类。因为 Maven 插件和测试都能执行仓库代码，不能在宿主直接构建；Runner 复制只读快照到容器临时工作区，用预热依赖离线执行。代价是仅支持已准备依赖的标准单模块项目。

**30–60 秒口述**

> 模型提出执行意图，Java 决定能否执行。比如只接收当前任务已发现的 testId，不给模型 Shell 或 Maven 参数入口。Runner 用固定参数，在断网、非 root、只读输入和资源受限的容器中执行 Target 的已有测试。判定时既看退出码，也看 Surefire XML 是否覆盖选中测试、是否实际执行及失败计数。这样不会把编译失败当业务缺陷，也不会把零测试的成功退出当验证通过。超时和异常走清理，并保存实际记录。

**递进追问**

1. **只限制 testId 就安全了吗？** 不够。ID 白名单控制选测；任务/提交绑定防止串用；Docker 控制代码执行边界。固定 argv 不代表仓库 POM 本身可信，所以仍需隔离且不向容器传 API Key、宿主凭证或 Docker Socket。
2. **退出码为 0 为什么不够？** 可能没有执行所选测试、测试被跳过或报告缺失。只有选中类齐全、计数可信、实际执行且无失败并且退出码为 0 才 PASSED。报告与退出码冲突是 INCONCLUSIVE；有效失败记录配非零退出码才判 TEST_FAILED。
3. **重复验证和超时怎么办？** 同任务 testId 集合去重排序作为键复用记录；不同集合最多三组。容器有执行时限，清理在 finally 中；清理失败降为 INCONCLUSIVE。不能承诺所有终态残留都会在重启自动重试清理，当前仍有已披露的 P2 限制。

**最值得读的三个入口**

| 源码入口 | 沿着什么看 |
|---|---|
| [ReviewSession.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewSession.java) · `execute / verify` | 六工具分派、任务预算、已发现测试集合、证据校验和测试结果复用。 |
| [VerificationRunner.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/VerificationRunner.java) · `run / createCommand / cleanup` | 固定命令、只读快照、断网、UID 1000、资源限制、超时与清理。 |
| [SurefireReports.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/SurefireReports.java) · `parse` | 选中类、XML testcase/计数与退出码的联合判定。 |

**最贴切的证据：** [C01 验证记录](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/verifications/ff731ce8-3738-437c-b4c3-75d949931dc3.json)：选中 DiscountPolicyTest，1 项执行、1 failure、0 error、0 skipped，退出码 1，清理成功。它证明 Target 的边界测试真实失败；隔离/超时负例另见 [M3 记录](C:/Users/skydusty/work/xm/docs/traces/M3-真实验证记录.jsonl)，不能拿一次 C01 成功执行证明所有安全约束。

**措辞修正：** “安全执行任意项目并证明提交引入缺陷”替换为“在受限 Docker 中验证受控项目的 Target 已有测试，记录失败观察”。容器内 XML 仍由构建产生，不是抗恶意伪造的证明。

### 4. Agent 运行可靠性

**当前建议简历原文**

> 以合法 submitReview、Node 零退出码及 Runtime 成功标记作为报告发布门槛，发布后才置为 COMPLETED；结合调用预算、超时、双有界线程池及请求幂等管理长任务。

**这句话承诺什么？** 用户不用占着提交请求等待模型；任务可查询、可追溯、有限排队，重启后有明确终态。没有承诺高并发吞吐、分布式可靠调度或 Agent 断点续跑。

**场景、方案与取舍。** Agent 等 Docker 时用户仍需查状态。审查 worker 等 Node，工具 HTTP 回调等独立测试 worker，Spring HTTP 线程可以处理查询。默认各一个 worker、队列容量 2/1，用简单背压控制资源；文件存储适合单机演示，代价是不提供数据库事务和分布式协调。

**30–60 秒口述**

> 模型说完成还不够：Java 要接受合法 submitReview，确认 Node 零退出和 Runtime 成功，发布正式报告后才把任务记为 COMPLETED。运行中用调用预算和超时限制长任务，独立审查与测试 worker 避免循环等待。Workflow 只管生命周期，不固定工具顺序；requestId 防重复登记。测试断言失败仍可完成审查，服务重启只识别中断和清理可确认资源，不恢复模型会话。

**递进追问**

1. **为什么两个线程池没有循环等待？** 不能只回答“因为分池”。等待链是审查 worker → Node → HTTP 回调 → 测试 worker → Docker；测试 worker 不回头等待审查 worker，也不申请回调持有的 Session 工具锁。状态查询读任务快照，不拿长工具锁。第三部分给出反例。
2. **并发提交和队列满怎么处理？** 短登记锁内按 requestId 查重、比较规范化输入并登记；同输入返回原 ID，不同输入 409。入队失败记录 FAILED/QUEUE_FULL 并返回 429；相同 requestId 再试仍返回该记录，重新发起需新 ID。
3. **停服后清理的是谁？** 先把旧非终态定为中断；容器依据保存记录并核对标签，Node 要核对 PID、启动时间与参数等归属信息，不能按名称批量杀。实际 M5 容器被移除，但 Node 为 ABSENT；Windows 另一探针是 UNCONFIRMED，不能声称恢复器已实测杀掉所有 Node。

**最值得读的三个入口**

| 源码入口 | 沿着什么看 |
|---|---|
| [ReviewWorkflow.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewWorkflow.java) · `submit / run` 及启动扫描 | 短登记锁、有界队列、活动 Session 和重启中断。 |
| [VerificationTasks.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/VerificationTasks.java) · `run` | 独立 worker、限时 Future.get、取消以及 finally 回到分析态。 |
| [ReviewJob.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewJob.java) · `complete / move / snapshot` | 先核对报告再完成；终态不能被晚结果恢复；查询读取快照。 |

**最贴切的证据：** [M5 实际 HTTP/停服记录](C:/Users/skydusty/work/xm/docs/traces/m5/live-validation.json)：完成任务 `5017145e-9551-4cc5-88fd-d964450b4c39` 在 VERIFYING 期间可查询，最终 COMPLETED 且验证为 TEST_FAILED；另一任务 `d15d35b1-2c42-4b6f-8f78-5f418b4af15a` 重启变 FAILED/INTERRUPTED，残留容器 REMOVED，晚工具请求 409。两项属于不同任务，不要串成同一次执行。

**措辞修正：** “高并发调度、故障自动恢复”替换为“单机有界异步执行、请求幂等及重启中断识别与可确认资源清理”。

### 5. Agent Evaluation

**当前建议简历原文**

> 构建固定 Git 案例开展 LLM/Agent 对照，新增跨文件缺陷与正常反例，完成19次策略对照及回归审查、102个任务内去重证据ID回查，保留误报、漏检及 Trace/Token 记录。

**这句话承诺什么？** 有固定输入、隔离标签、真实执行和可追溯统计。19次与102个来自后续CR实验；旧M6的6案、5组测试和28个证据是另一轮记录。二者不能混成准确率，Evidence数也不是正确缺陷数。

**场景、方案与取舍。** 系统跑通不等于比单次模型更有效。基线复用同一 Qwen 和相同初始 Diff 首页，只请求一次且无工具；Agent 通过真正的 M5 API 运行。案例机制标签与模型输入分离，语义判断按 finding 索引和报告哈希保存。保持六案小规模便于复核，代价是不能推导普遍准确率或统计显著性。

**30–60 秒口述**

> 我用固定Git案例区分运行完成和判断正确。旧M6的LLM与Agent同拿Diff首页，严格检出均2/3，工具的增量主要是真实测试与证据。随后用新旧契约策略做19次对照和回归，102个证据ID可回查；新策略在C07/C08取得具体调用方机制，但C09两组都误报。语义判分仍待作者确认，我会保留失败样本，不把运行完成率说成审查准确率。

**递进追问**

1. **这个对照公平吗？** 初始问题、模型和 Diff 相同，任务能力不同：基线一次无工具，Agent 多轮且能取额外信息，系统提示也因协议不同。它比较两种系统配置，不是隔离变量证明“模型推理变强”；基线只拿首页，不能称完整 Diff 基线。
2. **C03 有 finding 为什么还漏检？** 标准要求机制和位置匹配。它只说“如果用于预订窗口，可能立即过期”，没联系实际 `holdUntil / canPay` 和明确十五分钟契约。记录为部分提示、严格漏检，不能用 finding 数量代替检出数。
3. **失败和没有测试怎么计分？** 失败任务保留在完成率和缺陷分母；无适用能力的指标记 N/A，基线没有 Evidence 或测试不记零分。C03 无直接覆盖测试，两版无关烟测通过不能证明没有缺陷。语义判分表有填写不等于已获独立人工确认。

**最值得读的三个入口**

| 源码入口 | 沿着什么看 |
|---|---|
| [baseline.mjs](C:/Users/skydusty/work/xm/eval/baseline.mjs) · `runBaseline` | 单次同模型请求、无工具，保存原始输出与用量。 |
| [run.mjs](C:/Users/skydusty/work/xm/eval/run.mjs) · 脚本主流程 | 真实任务 API、状态轮询、报告和证据回查，不另写简化 Agent。 |
| [metrics.mjs](C:/Users/skydusty/work/xm/eval/metrics.mjs) · `validateJudgment / aggregate` | 报告哈希与 finding 分类绑定，缺陷/正常分母、缺失值和完成率。 |

**最贴切的证据：** [机器汇总](C:/Users/skydusty/work/xm/eval/results/summary/summary.json) 可对应 [案例标签](C:/Users/skydusty/work/xm/eval/labels.json)、[判分理由](C:/Users/skydusty/work/xm/eval/judgments.json) 与 [C03 原始报告](C:/Users/skydusty/work/xm/eval/results/ast-real/C03/agent/report.json)。它证明实验发生过且按既定标准统计；语义评价为 Codex 辅助复核草案，仍待项目作者确认。

**新实验补充：** [CR 对照报告](C:/Users/skydusty/work/xm/docs/CodeGuard-CR策略对照报告.md) 与 [原始审计](C:/Users/skydusty/work/xm/eval/contract/validation/result-audit.json) 支撑19次/102证据；新四案严格缺陷旧0/2、新2/2，正常误报两组均1/2，仍待作者确认。C09证明读到保护逻辑也可能误判。新统计入口是 [contract/summarize.mjs](C:/Users/skydusty/work/xm/eval/contract/summarize.mjs)。

**措辞修正：** “准确率提升、零误报”替换为“固定案例对照保留真实误报与漏检，并核验运行和证据事实”。数字不能脱离实验、分母和判分状态。

## 三、重点追问：把答案落到实际行为

### 1. 固定 Java 流程也能完成 C01，为什么仍然用 Agent？

可以，而且如果需求只有固定折扣类和固定测试，Java 脚本更便宜、稳定。选择 Agent 是为了探索**事前不知道应读哪个方法、哪个调用方或哪个测试**的任务，让下一步随证据变化。六工具限制了行动范围，没有预先固定顺序。

C01 证明闭环，C03 说明闭环并不保证探索充分；不能用一个简单边界案例证明 Agent 必然优于规则。当前源码中的三层责任是：Qwen 选择 → Pi 调度并回传 → Java 执行与管理状态。Java 决定 ANALYZING/VERIFYING/COMPLETED，不替模型判断下一次要查哪里。

模型请求次数与工具次数也不同：一轮可提出多个工具，或不提工具；拒绝的工具尝试也可能计数。C01 的 6 请求/6 调用只是巧合，实际只有四种工具。初始 Diff 是 Java 启动前生成的，不是本案模型额外调用 getChangeSummary。

### 2. Diff、源码、Evidence 和 Pi 上下文怎样联系？

| 对象 | 来源与作用 | 不能推出什么 |
|---|---|---|
| Diff 片段 | JGit 比较两个 Commit，初始首页及后续分页返回 | 不等于完整文件，也不证明全部 Diff 页被模型取回 |
| inspectCode 片段 | 对应 Commit 的源码，经方法/行范围选择和裁剪 | 文件完整返回也不代表模型完整理解 |
| Evidence ID | 持久化片段的标识，任务目录内绑定提交、blob、路径和行号 | UUID 存在不证明风险语义成立 |
| Pi 消息上下文 | 当前 Node 进程内的问题、工具定义和消息历史；工具 JSON 中可含片段及 ID | 不是 Evidence 文件目录，不会自动读取已落盘的一切，也不是长期 Memory |

当前 Java 在 `ReviewSession.execute` 通过时限、结果大小和成功审计后才登记可引用证据。`report` 按成功 inspect 的 ID 生成 codeCoverage，diff 单列；不会把磁盘上存在、但未成功返回的片段充作已读。存取机制可补读 [EvidenceStore.save/read](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/EvidenceStore.java)。

P1 后顶层摘要/覆盖说明由 Java 生成；`agentAnalysis` 保留模型原文并设 `coverageClaimsVerified=false`。因此 Java 核实的是版本、来源、返回范围及记录，不核实模型有没有注意到某行，也不证明证据支持其业务推断。旧 C01 报告没有这些新字段；[C02 重放报告](C:/Users/skydusty/work/xm/docs/traces/p1-fix/replay/C02/report.json) 才是修复后的确定性验证产物，两者不能混称为一次新模型运行。

### 3. testId、Surefire XML 与缺陷归因

`testId → 当前任务已发现的测试类 → Java 固定参数 → Docker` 是一条受控映射。实际 Maven 命令在 [run-tests.sh](C:/Users/skydusty/work/xm/runner/run-tests.sh)，采用离线模式并指定测试类；Agent 不提供命令片段。

| 实际观察 | 当前结果分类 |
|---|---|
| 所选类全部实际执行，XML 无失败且退出码 0 | PASSED |
| 所选类执行充分，XML 记录 failure/error，退出码非零 | TEST_FAILED |
| 超过执行时限 | TIMEOUT |
| 编译/依赖错误、缺报告、零执行、跳过或报告与退出码冲突 | INCONCLUSIVE |

C01 的 `includesThreshold` 失败说明当前 Target 与该断言冲突；再结合源码可解释边界变化。在线没有同时执行 Base，不能说“系统自动双测证明了本次提交引入缺陷”。评测建立标签时的 Base/Target 双版本测试是另一条受信任的夹具验证流程。

### 4. 为什么等待链没有死锁，失败测试却能完成任务？

当前等待链：`审查 worker 等 Node → Node 等 HTTP → HTTP 回调等测试 worker → 测试 worker 等 Docker`。HTTP 回调执行期间会持有 Session 工具锁，但测试 worker 不需要反向取得这个锁；查询读 ReviewJob 的 volatile 快照。登记锁只保护提交，不包住 Node/Docker 长等待。

如果把测试任务提交回只有一个 worker 的审查池，就会出现“审查 worker 等 Node，而 Node 等排在这个 worker 后面的测试”，形成循环等待。这是需要分池的具体原因，不是“线程池越多越好”。

`TEST_FAILED` 是被审查代码的测试观察；`COMPLETED` 是审查任务成功产生合法报告。C01 两者可以同时成立。反之模型异常退出、无合法提交、超时或发布失败才使任务 FAILED。`ReviewJob` 的终态保护使晚到的 `analyzing()` 不会复活失败任务。

停服恢复只认定中断和处理资源：M5 历史任务重启后为 FAILED/INTERRUPTED，保留证据。没有恢复 Pi 消息历史、没有接着调用下一工具。具体归属策略在 [RecoveryCleanup.recover](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/RecoveryCleanup.java)；Windows 无法确认参数时宁可保留未知进程。

### 5. C03 和量化数字应该怎样讲？

原 M6 的 C03 将默认保留时间从 15 改为 0。真实契约位于另一个类：`holdUntil(createdAt)` 加默认分钟数，`canPay` 要求当前时间严格早于截止时间；零分钟使创建后没有支付窗口。当时 Agent 只读取策略文件、搜测试，然后提交条件式风险，没有把调用方取回来。这是该历史实验的严格漏检，不是“什么都没看出”。

[原 C03 工具 Trace](C:/Users/skydusty/work/xm/eval/results/ast-real/C03/agent/tool-trace.jsonl) 显示没有调用 findReferences；请求也从第 1 行开始，未取得方法 symbolId。后续 contract-v1 已实现并另行重评：C03新三次取得调用方，不能回写旧漏检；实际主要靠SOURCE取证，稳定AST使用仍未证明。详见07。

| 数字 | 适合怎样使用 |
|---|---|
| 6 个 Git 案例、2 种核心模式、3 案 Context 对照 | 适合一页简历，表达完成规模 |
| 主 Agent 6/6 完成、5 组实际测试、28/28 Evidence 回查 | 可选一两项写“六案实测”；表达执行与追溯事实，不是正确率 |
| 严格检出两组均 2/3；正常误报基线 1/3、Agent 0/3 | 面试解释，须说明三个正/负样本、Codex 辅助判分待作者确认；不写“准确率提升” |
| 三案输入 50,304 对 62,779，差约 19.9% | 追问材料，默认不放简历主句；不能写稳定成本或速度优化 |

19.9% 的计算是 `(62,779−50,304)/62,779`，只比较 C02/C03/C04，输入量是多轮累计 Token，包含重发历史上下文。两组工具集合和总体预算相同，实际请求为 16 对 17；FULL_FILE C04 额外翻页，存在路径混杂。全部实际 inspect 从第 1 行开始，**没有证明 AST 方法定位的收益**。默认组耗时 72.644 秒，完整文件组 68.299 秒，默认组反而更慢。来源为 [历史评测报告](C:/Users/skydusty/work/xm/docs/CodeGuard-Agent评测报告.md)，不是 P1 后重跑的效果。

两组严格检出相同，并不抹掉工具的价值：C01/C02 从“模型指出风险”增加到了“有真实测试观察支持”。但多轮执行也增加 Token 和时间开销，且 C03 表明更多可用工具并不保证模型会使用。

## 四、上简历前的自检

以下练习均可离线阅读已有记录完成，不要求重新付费跑模型或故意终止当前服务。能解释“证据证明什么、没证明什么”，再把对应条目放到自己熟悉的项目描述中。

| 简历条目 | 必须讲清的机制 | 对应证据 | 自己完成的小练习与完成标准 |
|---|---|---|---|
| Agent | 模型选择、Pi 循环、Java 执行与正式发布 | C01 双 Trace | 搜索 `call_8305d7d8c92441e7943331b4`，找出请求、Java 返回和下一轮；指出本次是读 Target，而非 Java 固定先读。 |
| Context | 版本绑定、窗口裁剪、实际读取与模型说明分离 | P1 C02/C04 重放报告 | 在 C02 找到 `1–20/63`；在 C04 确认 CustomerProfileService 只在 diffEvidence。解释为什么 truncated=false 也可能不是完整文件。 |
| Harness | 已发现 testId 白名单、固定执行、XML/退出码联合判定 | C01 verification JSON | 用 `ff731ce8-3738-437c-b4c3-75d949931dc3` 找到记录，核对任务、Target、测试数、失败和清理字段；说明编译失败为何不能同样判定。 |
| Workflow | 有界队列、等待链、报告先于完成、重启中断 | M5 live-validation.json | 将完成任务与中断任务分开画状态线；找到 TEST_FAILED 与 COMPLETED 同存、晚请求 409；说明 Node ABSENT 不等于恢复器杀进程成功。 |
| Evaluation | 风险机制判分、分母、信息差异和成本口径 | C03 report、labels、judgments、summary | 对照三个文件写出 C03 缺的调用链证据；自行算 19.9%，同时列出路径差异、未触发 AST 和耗时更长三个限定。 |

**C01 查证坐标，练习时不用背 UUID：**

- 任务：`de7b0150-57f7-49bf-a39a-3ad2637d2e3a`。
- Base：`a94695d4ea50e518f9a73a777df652ae8a1daa7a`；Target：`f670468194f98320d3843126e4ac89235a03d74d`。
- 首次 Target 源码 Evidence：`39dca512-7fd2-4988-822e-9c9e21a738e5`，DiscountPolicy.java 第 1–6 行。
- [历史运行统计](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/runtime-stats.json)：6 请求/6 调用，输入 17,431、输出 978 Token。它证明这一轮的用量，不是性能指标。
- 当前版本的读取范围机制看 P1 源码与重放产物；C01 历史报告保留原样，不宣称是修复后重新生成。

回答时尽量采用“问题 → 机制 → 一条真实记录 → 边界”的顺序。若某个追问还只能背类名，就先完成该行练习；暂时不会的边界可以明确说尚未深入，不必把项目已有实现都说成个人已熟练掌握。

本手册只核对当前源码与既有证据，没有重新运行模型、Docker 或回归测试，也未改动源码、简历、标签和历史记录。
