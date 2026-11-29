# CodeGuard 项目终审报告

审计日期：2026-11-11。范围：当前源码、已审核方案、M1—M6 记录、固定留存 Trace、测试产物和评测标签。本轮没有修改业务代码、提示词、标签或原始模型实验结果，也没有重新调用付费模型。

## 1. 终审结论

项目已经达到个人校招工程项目的**功能与展示规模**：Git 提交取证、Pi 自主工具调用、Target Docker 验证、证据报告、异步任务及轻量评测均有真实实现，主链路不是单次 LLM 总结封装。Java 与 Node 的分工合理，没有为展示技术而引入数据库、消息队列或工作流引擎。

但“具备工程成果”与“可以熟练面试”是两件事。作者仍需掌握后附学习路线，尤其是 Agent 自主选择与 Java 确定性校验的边界。

- **P0：本次未发现。** 不等于对任意恶意输入完成了形式化安全证明。
- **P1：原 1 项，已于终审后定向修复。** 新报告的摘要与代码读取范围由 Java 生成，模型原文单列为未核实说明；历史报告保留原样。实现及回归见 [P1 修复与验证记录](./CodeGuard-P1修复与验证记录.md)。
- **P2：4 类。** 已披露的探索不足、支持范围、失败清理补偿和记录维护问题；均不要求企业级改造。
- **M1—M6：主体开发与真实执行成立。** M6 独立人工判分确认尚未完成，不能写成“已通过独立人工评测”；完成里程碑不等于质量问题清零。

五个技术亮点均成立，成立的是各自的实现机制与可复查验证，不是通用审查准确率、完整调用图、完全可信的模型语义或 Agent 断点续跑。

## 2. 本次验证方式

本轮交叉阅读生产类、测试和运行记录，并将独立只读审查用于 Agent/取证与 Runner/Workflow。结论由本报告汇总核对，没有将阶段完成报告或审查者意见直接当作执行事实。

| 本次操作 | 真实结果 | 证据 |
|---|---|---|
| 后端离线 Maven `verify`，启用 Docker | **63 项，0 失败、0 错误、0 跳过**；jar 重打包成功 | [backend-verify.log](./traces/final-audit/backend-verify.log) |
| TypeScript 编译 | 通过 | [typescript-build.log](./traces/final-audit/typescript-build.log) |
| 原有 Node 回归 | **10/10** 通过 | [node-tests.log](./traces/final-audit/node-tests.log) |
| 评测统计单元测试 | **3/3** 通过 | [eval-tests.log](./traces/final-audit/eval-tests.log) |
| 当前 jar 真实本机 HTTP 冒烟与重启 | 202；同 requestId 同 ID；冲突 409；错误 token 401；完成任务重启后仍可查询 | [http-smoke.json](./traces/final-audit/http-smoke.json) |
| 原始评测独立核对 | 9 个 Agent、6 个基线、12 份双版本真值记录的 SHA、代码片段、调用数、usage、报告哈希与关联记录一致 | [evaluation-audit.json](./traces/final-audit/evaluation-audit.json) |

本次排除 `M6FixtureTruthTest`，避免重写 M6 的固定真值文件；它的 6 项动态测试与 12 份 Docker 记录按历史证据核对。M6 全量运行的 **69 项** 是历史结果，不冒充本轮重新执行数。`target/surefire-reports` 仍可能有旧测试 XML，不能直接把目录合计当作本次测试数。

HTTP 冒烟用 Base=Target，走 `NO_JAVA_CHANGES` 分支，不调用模型、不执行仓库测试。它证明当前 jar 和 API/历史查询正常，不能代替 M4—M6 的真实 Agent 审查证据。

环境实测为 Java 17.0.21.0.2、Node 24.17.0、Docker Engine 29.8.0；本地 Runner 镜像 ID 与 M3/M6 记录一致。凭证只检查是否存在，不写入报告。

## 3. 架构与职责审计

```mermaid
flowchart LR
    CLI[PowerShell / eval] --> API[ReviewJobController]
    API --> WF[ReviewWorkflow / ReviewJob / JobStore]
    WF --> AP[AgentProcess]
    AP --> PI[Pi Agent / Qwen]
    PI -->|本机 HTTP 工具回调| TC[ReviewToolsController]
    TC --> S[ReviewSession]
    S --> A[M2Review / GitReview / JavaCodeIndex]
    A --> E[EvidenceStore]
    S --> VT[VerificationTasks]
    VT --> VR[VerificationRunner / Docker / SurefireReports]
    S --> RP[ReviewReport / 候选报告]
    AP -->|正常退出与成功统计| PUB[正式报告发布]
    PUB --> WF
```

| 模块 | 实际责任与结论 | 主要边界 |
|---|---|---|
| Pi Runtime / Qwen | `qwen.ts` 注册百炼 Provider；`full-review.ts` 创建原生 Agent，使用串行工具和原生终止钩子。Pi 管消息、工具协议和循环；项目管工具、预算及报告提交条件。无替代 SDK 的自写 Agent Loop。 | 模型是 `qwen3.6-plus` 别名，未确认不可变日期快照；不保证每次合理探索。 |
| Java / Node | Java 每任务启动一个 Node，一份 stdin JSON 传启动上下文；所有工具回执走 loopback HTTP。stdout 为 Trace，非另一套双向 IPC。 | 两套语言和构建链有学习成本，但没有额外协议状态机；本机 token 不是多租户权限系统。 |
| Git / AST / SymbolSolver | JGit 直接读取提交树和 blob、导出受限 Target 快照；JavaParser 定位方法；SymbolSolver 解析有限的项目内调用，无法确定时标候选。 | 不依赖工作区源码，不等于支持 worktree、所有 Maven 布局或完整运行时调用图。 |
| Context / Evidence | diff 首页驱动探索，方法或行窗口按需读取，限制字节和行数。Evidence ID 绑定任务、提交、blob、路径和片段。 | 没有向量 RAG、长期 Memory、复杂压缩；证据存在不自动证明模型描述正确。 |
| Harness / Runner | SDK schema + Java 工具分派、参数/任务/已发现 testId 校验；Docker 固定 argv、离线 Maven、非 root、断网、只读挂载、资源限制和清理。 | 容器是执行隔离，不是恶意构建报告的真实性证明；扩展依赖需重建受控镜像。 |
| Workflow / 存储 | 单审查 worker、单测试 worker及小型有界队列；任务级状态、提交幂等、JSON/JSONL、原子文件替换、重启中断和归属清理。 | 单实例；不做分布式恢复、排队时间 SLA 或 Agent Session 续跑。 |
| Evaluation | Git bundle、独立标签、单次基线、真实 M5 API、原始报告/Trace、判分表和统计脚本。 | 小样本一次运行，开发样本不独立；结构核对自动化，风险语义仍需复核。 |

没有不必要的接口/工厂体系。M1 `probe.ts`、M2 `review.ts` 和 M4 前台入口是保留的探针，并非第二套生产工作流；少量配置与工具适配重复可以接受。`ReviewSession` 同时承载工具与报告边界，职责偏集中但仍可直接追踪，不建议为拆类而拆类。

核心等待关系是：审查 worker 等 Node；Node 的 HTTP 工具请求等独立测试 worker。测试 worker 不回头申请 Session 工具锁，状态查询读取任务快照，因此未形成循环等待。每次 VERIFYING 后可回 ANALYZING；`TEST_FAILED` 可以对应一个正常完成的审查，不能与任务 FAILED 混淆。

## 4. 问题清单

### P0

本轮未发现已证实的核心错误或重要隔离边界失效。未进行任意恶意仓库的穷尽测试；结论限定于已声明的本机、标准单模块和受控依赖范围。

### P1-01：报告自述的源码覆盖范围超过真实读取范围（已修复）

**修复状态补记：** 新 inspectCode 返回文件总行数、完整文件和末行前缀标记；Java 只按成功返回的源码证据生成 codeCoverage，与 diffEvidence 区分。模型摘要及覆盖自述移至 agentAnalysis，固定标记未经核实。68 项 Java（含 Docker）、10 项 Node、3 项评测统计测试通过；C02/C04 历史工具参数重放通过，955 个历史文件哈希未变。详见 [修复记录](./CodeGuard-P1修复与验证记录.md)。下文保留终审时的问题、修复前位置及原始复现，未回写 M6 报告。

**位置：** `ReviewSession.java:148–149` 仅验证摘要/coverageNote 的文本长度，`:216–228` 把该自由文本发布到正式报告；`M2Review.java:165–178` 返回行窗口与 truncated，但未给文件总行数。

**真实复现 A：** [AST C02 正式报告第 45 行](../eval/results/ast-real/C02/agent/report.md) 称已审查 CustomerNames 的“完整上下文”。[工具 Trace 第 2、4 行](../eval/results/ast-real/C02/agent/tool-trace.jsonl) 实际只返回 Base/Target 各 1–20 行；对应 Git 文件有 63 行。

**真实复现 B：** [FULL_FILE C04 正式报告第 41 行](../eval/results/full-real/C04/agent/report.md) 称已查看 CustomerProfileService 的“完整源码”。[工具 Trace](../eval/results/full-real/C04/agent/tool-trace.jsonl) 只通过翻页取得该类双方第 3 行 diff，未对它调用 inspectCode。

**影响：** 用户或面试演示可能把局部取证理解为全文件审查。这不是伪造 Evidence ID，也不否定当前 NPE/测试结果，但影响报告可信度。不能说“Java 已校验所有报告语义”。`truncated=false` 在默认行窗口中只说明该窗口没有再次裁剪，不能当成读完文件。

**无模型调用的复核命令：**

```powershell
$auditReport = Get-Content eval/results/ast-real/C02/agent/report.json -Raw | ConvertFrom-Json
$auditReport.coverageNote
$auditReport.evidence | Where-Object path -like '*CustomerNames.java' |
    Select-Object side,startLine,endLine,truncated
$auditCase = Get-Content eval/cases.json -Raw | ConvertFrom-Json | Where-Object id -eq C02
$auditSpec = $auditCase.targetSha + ':src/main/java/example/CustomerNames.java'
@(& git -C $auditCase.repo show $auditSpec).Count # 63
```

**终审时最小建议（现已落实事实分区）：** inspectCode 提供文件总行数与完整性元数据；报告由 Java 展示实际读取路径和范围，将模型 coverageNote 标为分析说明。不建设语义审判平台或依赖关键词拦截；已存实验报告仍不修改。本次修复未改变原 Agent 提示词。

### P2-01：方法定位能力可用，完整 Agent 未充分使用

`JavaCodeIndex.java:70–90` 只有请求行落在方法中才返回可用 symbolId。M6 实际调用都从第 1 行开始，方法定位未被触发，也没有调用 findReferences；C03 在测试搜索为空后直接提交，未查看 ReservationService 契约。这是已披露的探索不足，不因漏一个 Bug 就否定 Agent 主链路。

旧 `review.ts:124–127` 的 M2 提示已明确利用 hunk 起始行；M2 留存真实 Trace 确实得到方法范围和两个 RESOLVED 调用点。若未来小范围改提示，可让完整入口优先按变更行定位，必要时在没有 symbolId 后重新定位；必须把参与此调整的案例标为调优样本并重验，不追改当前分数。

### P2-02：支持范围是有限分析与受控离线测试

`JavaCodeIndex.java:173` 的发现逻辑主要识别顶层类直接方法上的 Jupiter `@Test`；不能等同覆盖参数化、动态、嵌套、继承等所有 JUnit 5 形式。引用解析没有完整第三方 classpath，动态派发/生成代码不完整。离线镜像也不是任意 Maven 工程都可执行。

以只含 `@ParameterizedTest` 的类做 TESTS 搜索，会缺少候选；该分支本轮静态核对，未新增此夹具实测。既有文档已限定普通 `@Test` 与标准布局，保留限制即可。Docker 中生成的 XML/日志仍是不可信构建的运行观察，不能宣称抗恶意伪造测试报告。

### P2-03：清理失败的终态任务没有统一重试

`VerificationRunner.java:102–107` 清理失败会记录 `cleanupSucceeded=false` 并将结果降为 INCONCLUSIVE，正确避免假通过；`ReviewWorkflow.java:108–109` 启动恢复主要处理 INTERRUPTED。若清理暂时失败后任务已 COMPLETED，或以其他原因 FAILED，重启不会自动补清理。

**条件复现：** 容器已启动后让 Docker 删除临时失败，任务完成或因模型错误失败；恢复 Docker 并重启服务。可能残留容器，需按明确记录人工处理。本轮依据静态路径确认，未注入 Docker 故障，不伪称实测。

最小后续处理是针对 `cleanupSucceeded=false` 的已记录容器补清理，继续核对任务、名称和 Docker 标签；无需通用资源平台，也不能按名称前缀批量删除。

### P2-04：文档与归档维护

开发任务清单 M1/M2 仍有未勾选项，但对应源码、测试和真实 Trace 存在；不能据勾选状态判定未实现。M2 的真实模型取证主要保存在实现记录的内嵌 JSONL，独立归档粒度弱于 M4—M6。建议后续整理时同步清单、保留原始文件，不为此重新付费跑模型。

Windows Node 进程归属字段可能不可取，是已声明的操作系统边界：`node-recovery.json` 为 `UNCONFIRMED`，不能把它写成恢复器已实测杀死 Node。没有新增“强行清理未知进程”的建议。

## 5. M1—M6 验收逐项核对

状态口径：**实证**＝源码与真实运行/对应确定性测试均可查；**源码待实测**＝有路径但当前证据未覆盖；**文档项**＝只提出过；**未实现**＝当前没有该能力。测试替身只证明异常分支，不冒充模型自主能力。

| 阶段 | 真实入口与实现 | 测试及运行证据 | 判定与边界 |
|---|---|---|---|
| M1 | `probe.ts`、`qwen.ts`、`java-tool.ts`、`ReviewToolsController.execute` | `ReviewToolsHttpTest` 4 项；Node 服务不可用测试；[独立探针归档](./traces/m4/m1-probe.jsonl) 两轮 Qwen、同 callId、随机值最终一致 | **核心实证通过**。手动双进程探针独立保留；不把随机演示值当 Git 分析。 |
| M2 | `GitReview.load/readTree`、`M2Review.execute/inspect`、`JavaCodeIndex.locate/references/search`、`EvidenceStore`；`review.ts` | `M2ReviewTest` 10 项、Context 2 项；[M2 第 51 行起的真实 Trace](./M2-实现与验证记录.md) 含方法 3–5 行、两个 RESOLVED、测试检索和证据重读 | **核心实证通过**。本次重新执行确定性测试；真实模型路径复用历史内嵌 Trace。完整调用图未实现。 |
| M3 | `VerificationRunner.run`、`SurefireReports.parse`、`runner/run-tests.sh` | Runner Docker 测试 8 项、选择测试、XML 测试；[8 条固定结果](./traces/M3-真实验证记录.jsonl) 含正常、缺陷、隔离、超时与受限；本轮 Docker 回归再次通过 | **核心实证通过**。8 条记录不是“容器总共只启动 8 次”；零测试/编译失败不判业务缺陷。 |
| M4 | `M4ReviewCommand` → `AgentProcess.run` → `runFullReview` → 六工具 → `ReviewSession.submit/publish` | `AgentProcessTest`、`ReviewSessionTest`、`M4ToolsHttpTest`、Node 预算/提前结束等；[缺陷](./traces/m4/defect) 与 [正常](./traces/m4/normal) 原始报告、Trace 和验证记录 | **完整审查实证通过，P1-01 后续已修复**。历史报告不回写；两个最终案例都运行了测试，不能宣称正常案例一定跳过测试。 |
| M5 | `ReviewJobController`、`ReviewWorkflow.submit/run`、`ReviewJob`、`JobStore`、`VerificationTasks`、`RecoveryCleanup`、`scripts/codeguard.ps1` | 并发幂等/拒绝/超时/隔离/终态测试；[真实 HTTP 与中断记录](./traces/m5/live-validation.json)、完成和中断目录；本轮当前 jar 冒烟 | **异步与中断策略实证通过**。Node 归属可核对时的终止分支有源码，但本机实证为 ABSENT/UNCONFIRMED，不能称实测全部清理。无 Session 续跑。 |
| M6 | `eval/build/run/baseline/metrics/summarize.mjs`、模式开关、`M6FixtureTruthTest` | 6 案双模式、3 案 Context、12 份 Docker 真值、报告/Trace/ID 回查；本轮 3 项统计测试和独立核对 | **评测实现与执行通过；独立人工语义确认待完成**。没有改善严格检出率；窗口成本差不证明 AST 定位收益。 |

进一步区分容易误写的能力：

| 能力 | 当前证据等级 |
|---|---|
| M2 AST 方法定位、有限符号解析 | 有源码、JUnit 和 M2 真实模型 Trace |
| M6 中 AST 方法定位改善审查效果 | 没有运行证据；本轮全部从首行取窗口，未验证此效果 |
| 恢复器在可确认 PID/启动时间/参数时终止遗留 Node | 有源码；当前 Windows 未实证该终止成功分支 |
| 服务重启中断标记、明确归属的容器清理 | 有源码、测试及 M5 实际硬中断记录 |
| C03 所有直接测试均通过所以没有缺陷 | 错误说法；仅无关烟测通过，静态跨类契约仍被破坏 |
| 独立人工确认的语义判分 | 尚未完成，现为 Codex 辅助复核草案 |
| 在线自动运行 Base/Target 双版本测试 | 未实现；评测建立真值时双版本运行不等于在线能力 |
| RAG、长期 Memory、复杂上下文压缩、Agent 断点续跑 | 未实现，且不属于已审核核心范围；不作为缺陷 |

## 6. 评测结论重新核对

重新读取 labels、原始 findings、Git 内容和执行记录，结果符合现有严格计分标准：

| 案例 | 基线 | 完整 Agent | 核对依据 |
|---|---|---|---|
| C01 | 检出 | 检出 | 均定位门槛第 4 行及 100 被排除；Agent Target 真实断言失败 |
| C02 | 检出 | 检出 | 均指出删除 null 短路后的 NPE；Agent 3 项测试中 1 error |
| C03 | 严格漏检，部分风险提示 | 严格漏检，部分风险提示 | 条件式猜测没有联系实际 holdUntil/canPay 与十五分钟契约；Agent 未继续读调用方 |
| C04 | 条件式兼容风险误报 | 零发现 | 仓库内方法/生产调用/测试同步更名，包私有，无已知反射契约，两侧已知测试通过 |
| C05 | 零发现 | 零发现 | int 谓词等价 |
| C06 | 零发现 | 零发现 | 仅提取测试 helper，生产代码未改变 |

因此严格缺陷检出为 **2/3 对 2/3**，正常误报为 **1/3 对 0/3**；不能把 C03 的 finding 数算成成功，也不能因结果不漂亮而移除该案。若使用更宽松的“提示了某种风险”定义会得到不同数值，但不能事后替换当前标准。C01/C05 是开发样本；新增案例没有参与本轮系统提示调优。重新核对仍由 Codex 完成，未新增独立人类评分。

Agent 主实验 6/6 完成、5 组 Target 测试实际执行、28/28 报告 Evidence ID 有实际 HTTP 回查记录；finding 结构代码引用 11/11 有效、测试记录 5/5 一致。后两者验证的是引用与运行事实，不是模型语义准确率；原始报告中的 P1 反例仍保留，修复不追改实验结果。

### 19.9% 的准确口径

只比较 **C02/C03/C04**，不拿完整六案总量和三案对比：

| 指标 | 默认 AST/窗口模式 | FULL_FILE |
|---|---:|---:|
| 累计输入 Token | 50,304 | 62,779 |
| 累计输出 Token | 2,458 | 2,283 |
| 模型请求 / 工具次数 | 16 / 16 | 17 / 17 |
| Node 总耗时（含测试等待） | 72.644 秒 | 68.299 秒 |
| Docker 耗时 | 11.996 秒 | 11.653 秒 |
| inspect 返回源码字节累计 | 5,452 | 10,488 |

计算为 `(62,779 - 50,304) / 62,779 = 19.8713%`。输入 Token 是累计请求用量，包含重发历史上下文；本次缓存读写为 0，不是去重代码字符数。两组模型别名、初始 diff 内容、工具集合和 16/24/240 总预算相同，但实际调用次数不同。

C02 路径次数一致；C04 完整组额外翻了两页 diff，覆盖更多调用方信息。因而总差额同时受片段长度和模型探索选择影响。两组所有真实 inspect 请求都从第 1 行开始，未触发方法内 AST 定位。默认组反而更慢，严格检出相同；不能写成“AST 优化稳定降低 Token 19.9%，并提升审查质量/响应速度”。可写“在三案对照中观察到该累计输入差异”，并附限定。

## 7. 简历与后续动作判断

建议采用 [简历亮点与证据映射](./CodeGuard-简历亮点与证据映射.md) 的五条描述：强调可解释的机制，默认不放争议较大的百分比。可靠量化可选六案、五组真实测试、28 个证据回查；2/3 与误报计数须注明小样本、严格口径和待人工确认。

P1 覆盖自述已定向修复；后续由项目作者逐案确认语义判分，并沿 [源码学习路线](./CodeGuard-源码学习路线.md) 理解和复现核心行为。P2 作为已知限制保留，本轮未扩展。

本轮只交付审计与学习地图，不实施上述修复，不继续开发。
