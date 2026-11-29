# CodeGuard 简历亮点与证据映射

依据 2026-11-11 当前源码与 [终审报告](./CodeGuard-项目终审报告.md)。这里提供可核对的表述，不把 SDK 原生能力说成自研算法，不把小样本观察写成产品全局性能。

使用前提：作者能解释核心调用链、阅读对应测试并复现演示。主体由 Codex 协助完成不影响源码事实，但不能用未理解的实现冒充个人已掌握的能力。终审 P1 的覆盖范围自述尚未修正，语义评分也未获独立人工确认。

## 1. Agent 自主代码审查

**可以写：** 集成 Pi Agent Core 与百炼 Qwen，注册六个结构化工具，让模型根据已有 diff/证据选择读取、检索、测试和提交；Java 校验并发布报告。复用 SDK 原生消息、Loop、工具执行与终止机制。

**核心源码：**

- [qwen.ts](../agent-runtime/src/qwen.ts)：Provider、模型兼容项与环境凭证。
- [full-review.ts](../agent-runtime/src/full-review.ts)：`runFullReview`、`new Agent`、串行工具、`beforeToolCall`、`finishTurn`、事件与预算。
- [review-tools.ts](../agent-runtime/src/review-tools.ts)、[review-prompt.ts](../agent-runtime/src/review-prompt.ts)：工具契约与通用审查规则。
- [AgentProcess.java](../backend/src/main/java/io/codeguard/AgentProcess.java)、[ReviewSession.java](../backend/src/main/java/io/codeguard/ReviewSession.java)：任务子进程、工具边界、提交与发布门槛。

**证据：** [M1 随机值往返](./traces/m4/m1-probe.jsonl)；[M4 缺陷 Trace](./traces/m4/defect/agent-trace.jsonl)；[M6 C01](../eval/results/ast-real/C01/agent/tool-trace.jsonl)、[C03](../eval/results/ast-real/C03/agent/tool-trace.jsonl)、[C06](../eval/results/ast-real/C06/agent/tool-trace.jsonl) 呈现不同路径。`full-review.test.mjs` 验证预算、提前结束、非法提交修正及终止；测试替身不作真实自主能力证据。

**可用量化：** 主实验六案 Agent 6/6 完成；实际 34 次模型请求、34 次工具调用、5 组 Target 测试。每项须注明是本轮固定样本，不是任意仓库保证。

**不能夸大：** 没有自研 Agent 算法、多 Agent、完整自动缺陷检测或固定准确率提升。C03 未继续查调用方；M6 未调用 findReferences。Pi 决定模型轮次协议，项目控制工具及预算；Java 没有固定执行六工具顺序。

**面试高概率追问：**

- 模型下一步调用什么由谁决定？Pi、工具实现、ReviewWorkflow 各负责什么？
- 合法 submitReview 后如何结束循环，为什么还要等 Node 正常退出才能发布？

## 2. Context Engineering 与证据回溯

**可以写：** 从两棵 Git 提交树提取差异，以有界 diff 启动上下文；按方法/行位置读取关联代码，用有限 SymbolSolver 查询调用点；先保存 Evidence 再返回 ID，确保报告可回到提交、blob、路径和行范围。

**核心源码：** [GitReview.load/readTree](../backend/src/main/java/io/codeguard/GitReview.java)、[M2Review.summary/inspect/clip](../backend/src/main/java/io/codeguard/M2Review.java)、[JavaCodeIndex.locate/references/search](../backend/src/main/java/io/codeguard/JavaCodeIndex.java)、[EvidenceStore.save/read](../backend/src/main/java/io/codeguard/EvidenceStore.java)。`ReviewSession.readEvidence` 约束可引用的任务内证据。

**证据：** `M2ReviewTest` 覆盖工作区脏文件、增改删、精确方法定位、RESOLVED/CANDIDATE、删除声明后的文本回退、裁剪及路径边界；`ContextModeTest` 覆盖方法片段与受控完整文件模式。[M2 真实 Trace](./M2-实现与验证记录.md) 得到方法 3–5 行和两个已解析调用点；[M6 API 回查记录](../eval/results/ast-real/C02/agent/api-checks.json) 可查。

**可用量化：** M6 主实验报告中 28/28 Evidence ID 的实际 HTTP 回查匹配。三案默认窗口组累计输入 50,304、完整候选文件组 62,779 Token，相差约 19.9%；仅适合作为附带限定的实验观察，默认不放进一页简历主描述。

**不能夸大：** 不是向量 RAG、长期 Memory 或复杂压缩；不是完整 Java 调用图。M6 实际都从首行读取，验证了窗口/字节裁剪，未验证 AST 定位带来的效果。19.9% 包含 C04 的路径差异，默认组还更慢。有效 ID 不自动证明模型语义或完整覆盖，终审 P1 仍存在。

**面试高概率追问：**

- Evidence、Session 和当前模型上下文有什么区别？为什么 ID 有效不等于结论正确？
- 19.9% 的分母是什么，为什么不能完全归因于 AST？RESOLVED 和 CANDIDATE 如何区分？

## 3. Agent Harness 与 Docker 验证

**可以写：** 在 SDK schema 外增加 Java 任务/路径/testId 和预算校验；Agent 只提交测试 ID、假设和证据，Runner 构造固定 argv，在受限容器中离线运行已有测试。结合 Surefire XML、测试类覆盖与退出码区分结果。

**核心源码：** [ReviewToolsController](../backend/src/main/java/io/codeguard/ReviewToolsController.java)、`ReviewSession.verify`、`M2Review.verificationInput`、[VerificationRunner](../backend/src/main/java/io/codeguard/VerificationRunner.java)、[SurefireReports](../backend/src/main/java/io/codeguard/SurefireReports.java)、[run-tests.sh](../runner/run-tests.sh)、[Dockerfile](../runner/Dockerfile)。

**证据：** `VerificationSelectionTest`、`SurefireReportsTest`、`VerificationRunnerDockerTest`；[M3 真实记录](./traces/M3-真实验证记录.jsonl) 有正常通过、真实断言失败、禁用/编译/缺依赖受限、超时和隔离探针。M6 C01/C02 的 Verification 文件与报告一致。

**可用量化：** 非 root UID 1000、无网络、只读快照、2 CPU/2 GiB/128 PID、默认容器执行 120 秒，是配置事实而非性能。主 Agent 5 组实际测试、两案观察到失败。M3 留存 8 条完整结果，不能说整个项目只启动过 8 个容器。

**不能夸大：** Docker 不是绝对安全、强多租户沙箱或恶意报告防伪；只支持已准备依赖的标准项目。在线仅测 Target，不能仅靠失败断言“本次提交引入”。PASSED 只覆盖所选测试；TEST_FAILED 与任务 FAILED 不同。

**面试高概率追问：**

- 为什么 Maven 退出码为 0 仍不能判 PASSED？编译失败、断言失败、零测试怎样区分？
- 为什么不能在宿主执行仓库 Maven？只读输入、可写工作区、日志/TAR 输出及 finally 清理如何配合？

## 4. Workflow、异步执行与持久化

**可以写：** 使用显式任务状态与两个有界执行器，支持立即提交、状态查询、请求幂等、文件持久化和重启中断处理；保留每任务独立 Agent 子进程与证据目录。

**核心源码：** [ReviewJobController](../backend/src/main/java/io/codeguard/ReviewJobController.java)、[ReviewWorkflow](../backend/src/main/java/io/codeguard/ReviewWorkflow.java)、[ReviewJob](../backend/src/main/java/io/codeguard/ReviewJob.java)、[JobStore](../backend/src/main/java/io/codeguard/JobStore.java)、[VerificationTasks](../backend/src/main/java/io/codeguard/VerificationTasks.java)、[RecoveryCleanup](../backend/src/main/java/io/codeguard/RecoveryCleanup.java)、[codeguard.ps1](../scripts/codeguard.ps1)。

**证据：** `ReviewWorkflowTest` 的并发提交、队列满、任务隔离、超时和关闭所有权；`ReviewJobTest` 的先发布报告和终态保护；`VerificationTasksTest` 的独立 worker；`RecoveryCleanupTest/RecoveryCleanupDockerTest` 的归属处理。[M5 实际 HTTP 与重启记录](./traces/m5/live-validation.json) 显示 VERIFYING 可查询、硬中断后 FAILED/INTERRUPTED、晚请求 409、历史任务仍可查。

**可用量化：** 默认 1 个审查 worker + 1 个测试 worker、等待容量 2/1；是背压设计参数，不是高并发吞吐。202/409/429 是接口行为。单次提交 288 ms 只能作为一次观测，不适合作为延迟优化指标。

**不能夸大：** 没有消息队列、分布式调度、数据库事务或 Agent 断点续跑。重启是定中断终态并清理可确认资源。Windows Node 归属探针为 UNCONFIRMED，不能说恢复器已实测杀掉所有遗留 Node；清理失败终态任务的重试也有 P2 缺口。

**面试高概率追问：**

- 审查 worker 等 Node，HTTP 回调又等测试，为什么不会形成线程池循环等待？
- requestId 幂等、报告与 COMPLETED 的先后顺序、晚到结果和重启任务分别如何处理？

## 5. Agent Evaluation

**可以写：** 构建固定 Git 案例与独立标签，以同一模型和相同初始 diff 对照单次 LLM 与真实 M5 Agent，记录风险机制判分、引用、测试、工具、Token 和耗时，并追加有限 Context 对照。

**核心源码：** [build.mjs](../eval/build.mjs)、[baseline.mjs](../eval/baseline.mjs)、[run.mjs](../eval/run.mjs)、[metrics.mjs](../eval/metrics.mjs)、[summarize.mjs](../eval/summarize.mjs)、[judge-template.mjs](../eval/judge-template.mjs)；[cases](../eval/cases.json)、[labels](../eval/labels.json)、[judgments](../eval/judgments.json)。

**证据：** 六个案例的两个 Git bundle；`M6FixtureTruthTest` 和 [12 份真值记录](../eval/truth)；[主实验](../eval/results/ast-real)、[Context 实验](../eval/results/full-real)、[机器汇总](../eval/results/summary/summary.json)、[本次独立核对](./traces/final-audit/evaluation-audit.json)。评测统计测试验证分母、不适用项、判分绑定与覆盖范围。

**可用量化：** 6 案×2 核心模式 + 3 次 Context Agent；主组完成 6/6。严格检出两组 2/3，正常误报为基线 1/3、Agent 0/3；这些语义计数须带小样本及待项目作者人工确认的限定。失败和被拒绝的预检没有删除，不把没有执行的基线专有指标当零分。

**不能夸大：** 不证明优于成熟工具；没有 LLM 裁判、统计显著性或独立盲评。C01/C05 是开发样本；基线仅拿初始 diff 首页，Agent 有额外工具/信息/请求预算，两组差异不等于推理能力单独提升。C03 是实测漏检，不能藏掉。

**面试高概率追问：**

- 为什么有 finding 的 C03 仍记漏检？如何定义误报，怎样避免标签泄漏？
- 失败任务、N/A、Token 缓存及重复上下文如何统计？如何区分测试验证与风险识别？

## 6. 量化数据使用分级

| 数据 | 建议使用方式 | 依据与限制 |
|---|---|---|
| 六个固定 Git 案例、双模式、三次 Context 对照 | 可以直接作为完成规模 | 有清单、SHA、bundle、manifest 和原始输出 |
| 主 Agent 6/6 完成、5 组真实 Target 测试、28/28 Evidence 回查 | 可以写本样本实测，勿外推 | 这是执行/引用事实，不是检测准确率 |
| 两组严格检出 2/3；正常误报 1/3 对 0/3 | 放评测报告，面试解释；简历一般不放 | Codex 辅助判分草案、三个正负样本、开发集混入 |
| 三案输入 50,304 对 62,779，差约19.9% | 有限定的实验描述，不作为稳定性能提升 | C04 多一次模型请求/不同取证，未触发 AST 方法定位；裁剪组更慢 |
| 本轮 63 Java + 10 Node + 3 统计测试通过 | 可在项目说明列验证结果 | 63 排除了会重写真值的6项；M6历史69不冒充本轮数 |
| 单次提交288ms、单案模型/容器秒数 | 作为原始观测 | 不构成 QPS、P95 或优化收益 |

## 7. 推荐的五条精炼简历描述

项目名可用：**CodeGuard｜Java 代码审查与受控回归验证系统**。

1. 基于 Pi/Qwen 构建自主代码审查 Agent，通过六个受控工具完成变更调查、测试选择与证据报告，复用 SDK 原生循环和终止机制。
2. 使用 JGit 按 Commit 读取源码，结合 JavaParser 方法定位、有限引用查询与片段裁剪构建按需上下文，以 Evidence ID 实现版本和代码位置回溯。
3. 实现 Java 工具 Harness，约束任务、路径、测试选择及预算，在断网非 root Docker 中离线执行 JUnit，结合 Surefire XML 区分失败、超时与构建受限。
4. 使用双有界线程池和显式状态机提供异步审查，支持请求幂等、JSON 持久化、报告发布及重启中断识别与归属清理。
5. 构建六个固定 Git 案例的 LLM/Agent 对照与三案 Context 实验，保留 Trace、Token 和漏检记录；主 Agent 实测五组测试、28 个证据 ID 可回查。

这些条目不宣称覆盖所有风险、不写稳定的19.9%优化、准确率提升或断点续跑。技术细节和数字须能沿对应链接解释；P1 未修前演示时尤其要说明 Java 验证的是来源与状态，而不是所有自然语言结论。
