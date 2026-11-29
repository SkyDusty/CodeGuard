# CodeGuard P1-01 修复与验证记录

日期：2026-11-11。本轮仅修复报告审查覆盖范围的事实一致性，不开发 P2，不修改 Pi Loop、工具名称/入参、Docker Runner、Workflow 或 Evaluation 实现，不调用付费模型。

## 1. 问题与修复结果

原报告把模型提交的 summary、coverageNote 作为正式摘要/覆盖说明展示。历史 C02 只取得 CustomerNames.java 的 1–20 行（共 63 行），却称已读“完整上下文”；FULL_FILE C04 对 CustomerProfileService 仅取得 diff，却声称看了“完整源码”。证据 ID 本身正确，问题在于模型覆盖自述未与 Java 的实际返回范围区分。

修复后，**新报告**以 Java 生成的 summary、coverageNote 和 codeCoverage 表述可验证事实；模型原文移至 agentAnalysis，并固定 `coverageClaimsVerified=false`。模型仍可提出不准确的分析，但它不再作为 Java 已验证的读取事实发布。

完整文件指同一提交版本的文件内容已通过 inspectCode 返回，不代表模型已理解所有内容或完成所有风险检查。HTTP 传输成功和模型实际注意到哪些文本也不是本模块能证明的事实。

## 2. 修改文件

| 文件 | 修改内容 |
|---|---|
| [M2Review.java](../backend/src/main/java/io/codeguard/M2Review.java) | inspectCode 返回增加 fileLineCount、partialLastLine、completeFile；总行数来自对应 Git Commit 的 Source，原参数及范围/字节预算保留。 |
| [ReviewSession.java](../backend/src/main/java/io/codeguard/ReviewSession.java) | 通过时限、结果大小和成功审计后再登记可引用事实；按 codeIds 形成覆盖，按 changeIds 单列 diff，不扫描目录中未返回的证据充数；生成客观摘要并隔离模型原文。 |
| [ReviewReport.java](../backend/src/main/java/io/codeguard/ReviewReport.java) | 新增简单 record：CodeRead、CodeCoverage、AgentAnalysis；按实际行范围合并判断完整覆盖，Markdown 分区展示事实与主观说明。 |
| [ReviewCoverageTest.java](../backend/src/test/java/io/codeguard/ReviewCoverageTest.java) | 新增 5 项针对性回归，包含历史工具参数重放。 |
| [ContextModeTest.java](../backend/src/test/java/io/codeguard/ContextModeTest.java) | 补充工具返回的文件总行数、完整文件及末行前缀断言。 |
| [M5JobsHttpTest.java](../backend/src/test/java/io/codeguard/M5JobsHttpTest.java) | 对异步任务报告 HTTP 返回的覆盖信息和未核实说明补充断言。 |
| [项目终审报告](./CodeGuard-项目终审报告.md) | 小范围更新 P1 修复状态，保留历史问题与原始复现。 |

**EvidenceStore 未改格式。** ID、Commit、blob、路径、实际行号和片段继续按原方式保存和查询；文件总行数从已绑定提交的源码计算。新元数据保存在 inspectCode 结果/工具 Trace 和正式报告中，不需要迁移历史 Evidence。

## 3. 覆盖信息如何计算

报告保留原 evidence 索引及 findings/verifications，增加三部分：

- `diffEvidence`：初始 diff 或成功分页返回的差异片段。即使某个 diff 恰好包含一个短文件的全部行，也不视为 inspectCode 读取。
- `codeCoverage`：仅来自本任务成功返回的 inspectCode 证据，按 Commit 侧和文件分组；包含 commit、path、fileLineCount、reads 和 completeFile。每项 reads 带 Evidence ID、真实范围、范围裁剪及末行前缀标记。
- `agentAnalysis`：保留模型原始 summary/coverageNote，标明覆盖自述未经核实。顶层 summary/coverageNote 改由 Java 生成，不再承载模型的覆盖宣称。

对同一文件版本，Java 根据已返回的真实证据合并连续/重叠行范围：从第 1 行到最后一行无缺口、且所有行内容完整返回，才标记 completeFile。若只返回了超长行前缀，即使 startLine=endLine=fileLineCount=1，也不是完整文件。

`truncated` 保持原含义：请求的方法/窗口是否被再次裁剪。它为 false 不代表完整文件；应结合 fileLineCount、completeFile 和 partialLastLine 判断。

Markdown 依次列出 Java 事实摘要、变更与 diff、Java 已验证的源码读取范围、Agent 风险判断、实际测试记录和“Agent 分析说明（未经核实）”。模型原始摘要和覆盖自述使用引用块，不能混入前面的客观覆盖表。未加入关键词黑名单、语义裁判或第二个模型。

## 4. 历史案例验证

读取原 cases.json 的仓库/SHA，并将原 Java tool-trace 中四个代码工具的**请求参数**重放到当前真实 JGit/JavaParser 工具。使用新的任务 UUID 和临时 Evidence 目录，保存新报告到独立目录。没有重放 runVerification，也没有重跑模型或重做风险判分；测试提交空 findings，原 summary/coverageNote 只用于验证隔离。

| 案例 | 新报告中的客观结果 | 验证 |
|---|---|---|
| C02 / AST | BASE、TARGET CustomerNames 各为 1–20 / 63 行，completeFile=false；目标测试文件实际取得 1–8 / 8 行，completeFile=true | 模型“完整上下文”只保留在未核实分析区；证据 Commit、ID 和实际范围与保存文件一致。 |
| C04 / FULL_FILE | CustomerNames 两侧各为 1–63 / 63 行，completeFile=true；CustomerProfileService 只在 diffEvidence，没有 codeCoverage 项 | 未 inspectCode 的调用方不会被标记完整；原“完整源码”说法只在未核实分析区。 |

独立保存的新产物：

- [C02 重放报告](./traces/p1-fix/replay/C02/report.md)、[JSON](./traces/p1-fix/replay/C02/report.json)、[新工具 Trace](./traces/p1-fix/replay/C02/tool-trace.jsonl)。
- [C04 重放报告](./traces/p1-fix/replay/C04/report.md)、[JSON](./traces/p1-fix/replay/C04/report.json)、[新工具 Trace](./traces/p1-fix/replay/C04/tool-trace.jsonl)。
- [重放摘要](./traces/p1-fix/replay-summary.json)，每个目录的 evidence/ 保留报告引用的证据文件。

上述新报告的测试记录为 0，明确写为未执行测试。未核实分析中保留的历史测试说法不代表本次又执行了测试，不能拿这两份重放报告重算 M6 检出率。

## 5. 真实测试结果

| 验证 | 实际结果 | 记录 |
|---|---|---|
| 新增 5 项先运行旧实现 | **5 失败、0 错误**：缺少范围元数据/客观覆盖，且被拒绝的结果仍可登记为已读取 | [red-tests.log](./traces/p1-fix/red-tests.log) |
| 新增测试与相关报告/进程/HTTP 测试 | **25 通过，0 跳过** | [targeted-tests.log](./traces/p1-fix/targeted-tests.log) |
| 完整后端回归、Docker 启用、jar 打包 | **68 通过，0 失败、0 错误、0 跳过**，BUILD SUCCESS | [full-regression.log](./traces/p1-fix/full-regression.log) |
| TypeScript 编译 | 通过 | [typescript-build.log](./traces/p1-fix/typescript-build.log) |
| Node 原有回归 | **10/10** 通过 | [node-tests.log](./traces/p1-fix/node-tests.log) |
| 原有评测统计测试 | **3/3** 通过 | [eval-tests.log](./traces/p1-fix/eval-tests.log) |

新增 5 项覆盖：C02 局部读取与原文隔离、C04 diff-only 调用方、分段读取有缺口/补齐后的并集、超长单行前缀、被结果大小预算拒绝后不能当作成功源码返回。其他测试继续验证六工具、证据/验证绑定、Pi 提交/终止、异步报告、幂等、超时及 Docker 隔离和清理。

68 项由上次非真值回归的 63 项 + 新增 5 项组成。显式排除了会改写原评测真值的 `M6FixtureTruthTest`；历史的 6 项双版本真值和本轮不重复执行的付费模型实验不计入本轮测试数。

## 6. 历史数据保护

修改前对 eval/ 全目录及两份 M6 文档做 SHA-256 快照，覆盖原案例、标签、判分、报告、Trace、验证记录、bundle 等共 **955 个文件**。修改后全部匹配，变动/缺失为 0。

证据见 [history-before.json](./traces/p1-fix/history-before.json) 与 [history-check.json](./traces/p1-fix/history-check.json)。没有覆盖 M6 原产物，也没有重算或修饰既有实验数字。新验证只写 backend/target/p1-results 与 docs/traces/p1-fix。

## 7. Windows PowerShell 复现

使用已准备的依赖、Docker Desktop 和 `codeguard-runner:m3`，不需要 API Key，不下载安装依赖或重新跑模型。

```powershell
Set-Location C:\Users\skydusty\work\xm
$env:JAVA_HOME='C:\Users\skydusty\AppData\Local\CodeGuard\jdk17\jdk-17.0.21.0.2+1'
$p1Mvn='C:\Program Files\JetBrains\IntelliJ IDEA 2026.1.3\plugins\maven\lib\maven3\bin\mvn.cmd'
$p1Repo='C:\Users\skydusty\AppData\Local\Temp\codeguard-m1-m2'
Push-Location backend
& $p1Mvn -o "-Dmaven.repo.local=$p1Repo" '-Dtest=ReviewCoverageTest,ContextModeTest,ReviewSessionTest,AgentProcessTest,M4ToolsHttpTest,M5JobsHttpTest' test
$env:CODEGUARD_DOCKER_TESTS='true'
$env:CODEGUARD_EVAL_TRUTH='false'
& $p1Mvn -o "-Dmaven.repo.local=$p1Repo" '-Dtest=*,!M6FixtureTruthTest' verify
Pop-Location
Push-Location agent-runtime
npm run build
npm test
Pop-Location
node --test eval/test/*.test.mjs
```

历史重放测试要求既有 eval/cases.json、Git 夹具和原始工具 Trace 在位；夹具若不在，可先沿 M6 文档从已有 bundle 恢复。无需运行被审查仓库的宿主 Maven。

## 8. 剩余限制与停止点

- 修复保证新报告覆盖事实来自 Java 的真实返回范围，不保证模型真的理解了全部内容，也不校验每个风险判断的语义。
- 历史报告保持原样，不会自动迁移或补出 codeCoverage。原始 P1 复现仍应在历史记录中看见，不能把它们当成修复后的展示。
- report.json 顶层 summary/coverageNote 现在为 Java 说明，模型原文在 agentAnalysis；工具调用的六个名称和入参未变。Evidence 格式和查询方式未变。
- 新工具元数据可能影响未来模型上下文用量，本轮没有重跑付费评测，不将旧19.9%观察说成修复后的新实验结果。
- C03 探索不足、清理重试和其他 P2 未处理。

P1-01 的定向修复与回归验证完成，本轮停止。
