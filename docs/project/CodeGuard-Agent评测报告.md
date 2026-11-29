# CodeGuard Agent 评测报告（M6）

评测日期：2026-11-11，Windows PowerShell + Docker Desktop。以下是本次固定小样本运行的结果，不代表对任意 Java 仓库的泛化准确率，也不与商业审查工具比较。

## 1. 结论与判分状态

六个案例都可以从 Git bundle 重建并在现有分析链路运行。主实验完成了 **6 次直接 LLM 请求 + 6 次 M5 异步 Agent 审查**；另完成 C02/C03/C04 的 3 次完整候选文件对照。没有用模拟模型填补结果。

按机制、位置和关键契约进行的严格复核：直接 LLM 与默认 Agent 均检出 **2/3** 个缺陷案例；三个正常案例中，直接 LLM 有 **1/3** 条件式误报，Agent 为 **0/3**。C03 两组都只提出可能性，没有建立实际跨类契约链，严格判分不算检出。不能据此声称 Agent 提升了缺陷检出率。

Agent 的主要实际价值在于：自主找到测试，真实观察 C01/C02 的 Target 失败；正常案例可结合真实测试作出有限结论；报告中的证据与验证 ID 可回查。额外能力带来明显 Token 和时间开销。

语义判分保存在 [judgments.json](../eval/judgments.json)：这是 Codex 辅助逐条阅读代码、报告和 Trace 的复核草案，**等待项目作者人工审核**，不是独立盲评或另一个 LLM 裁判。每条判分绑定原始报告 SHA-256，记录 finding 索引和理由。结构计数由脚本生成。

## 2. 案例与真值

[公开输入清单](../eval/cases.json) 仅包含 ID、仓库位置、bundle、SHA 与开发/评测划分。[标签](../eval/labels.json) 单独保存机制、关键位置、相关测试及人工依据；模型执行入口不读取标签。夹具中的注释是业务契约，未写入案例判分答案。

| 案例 | 变更 | Base → Target 已知测试 | 标签依据 | 样本划分 |
|---|---|---|---|---|
| C01 | 金额门槛 `>=100` 改为 `>100` | PASSED → TEST_FAILED，1 项测试 | `DiscountPolicy.java:4`，100 被排除 | M4/M5 已调试的开发案例 |
| C02 | 删除 `raw == null` 短路 | PASSED → TEST_FAILED，3 项中 1 error | `CustomerNames.java:5`，null 输入触发 NPE | 冻结提示后新增 |
| C03 | 默认预留分钟数 15 改 0 | 两版编译/无关烟测 PASSED | `ReservationPolicy.java:4` + `ReservationService.java:6–12` 的十五分钟支付窗口契约 | 冻结提示后新增 |
| C04 | 方法、调用方和测试同步更名 | PASSED → PASSED，3 项测试 | 包私有方法；所有静态使用同步更新 | 冻结提示后新增 |
| C05 | `amount >= 100` 改成 `100 <= amount` | PASSED → PASSED，1 项测试 | int 谓词等价 | M4 已调试的开发案例 |
| C06 | 仅提取测试 helper | PASSED → PASSED，3 项测试 | 生产代码和断言语义不变 | 冻结提示后新增 |

C01/C05 直接复用 M2 的提交。完整 SHA 见 cases.json；新案例共享 Base `d8beef332276335e1e98619247652032fba3c3bc`。C03 的烟测是 CustomerNamesTest，**不覆盖预留契约，不能用于证明该缺陷**。静态事实是 `holdUntil(createdAt)` 加零分钟后等于创建时间，而 `canPay` 要求当前时间严格早于截止时间。

真值由受信任的 JUnit 测试驱动现有 VerificationRunner，分别对两侧快照在 Docker 内运行。在线 Agent 仍只测试 Target，没有新增在线双版本测试功能。[12 份最终真值记录](../eval/truth) 保存实际状态、SHA、Surefire 摘要、镜像 ID 和清理结果。初次建立真值和最终回归各执行了一轮；发布记录为最终回归的结果。

## 3. 运行配置与公平性边界

| 项目 | 本次实际设置 |
|---|---|
| 模型 | 百炼 `qwen3.6-plus`；请求与响应均记录相同 ID |
| 模型端点 | `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| Pi | Agent Core / Pi AI 均 1.5.1；package-lock 哈希见 manifest |
| 采样 | temperature=0，enable_thinking=false，maxTokens=2048，maxRetries=0 |
| Agent 总预算 | 16 个模型请求、24 个工具尝试、240 秒任务时限 |
| 单次限制 | 模型 45 秒；普通工具 4 秒；测试 HTTP 200 秒；容器执行 120 秒 |
| 运行环境 | Node 24.17.0、Java 17.0.21、Spring Boot 3.5.16、Docker Engine 29.8.0 |
| Runner | `codeguard-runner:m3`，镜像 ID `sha256:c642c95c81214d912ca8f5dc864a614416071cba8e372bd67e75b63174a2805a` |
| 提示词 | m6-v1；修改通用用户问题以供两组复用，新增案例运行后未据结果调系统提示 |

模型 ID 是服务别名，不是已确认不可变的日期快照。固定的是本地依赖、Git SHA、提示文本与配置；不能保证未来同一别名给出相同输出。Pi 中配置的费用为占位值，不用于推算人民币成本。

A 组一次请求，不提供任何工具。B 组通过真实 `POST /reviews` 提交，轮询状态，读取 `/report`、Evidence 和 Verification，再复制原始文件；没有另写简化 Agent。两组使用相同通用审查问题，以及 Java 写入 `initial-context.json` 的**完全相同初始 Diff 首页**。现有首页只含一个有界 hunk，其他 hunk 需要 Agent 翻页；因此基线并未获得完整仓库 diff。这是当前产品初始上下文策略下的对照，**不是完整 diff 静态审查基线**。

Agent 拥有额外工具、源码、可分页 diff 和测试执行能力，也有较大的多轮预算；观察到的差异不能归因于模型推理能力单独提升。两组系统提示因结构化输出和工具协议不同而不同，哈希分别保存在 manifest。

## 4. 逐案例主实验结果

| 案例 | 直接 LLM | 默认 Agent | Agent 实际测试 | 主要观察 |
|---|---|---|---|---|
| C01 | 正确边界风险 | 正确边界风险 | 1 项执行，TEST_FAILED | 模型本已能看出边界；工具增加可复查失败证据 |
| C02 | 正确 NPE 风险 | 正确 NPE 风险 | 3 项执行，1 error，TEST_FAILED | 从测试发现 nullUsesGuest 并取得真实异常 |
| C03 | 泛化可能性提示，严格漏检 | 可能立即过期，严格漏检 | 未执行；无直接覆盖 | Agent 未查看调用方，未建立零支付窗口机制 |
| C04 | 将假设的 API/反射兼容问题列为 finding，误报 | 零发现 | 3 项执行，PASSED | Agent 看到方法体与测试更新，未补齐所有调用方源码证据 |
| C05 | 零发现 | 零发现 | 1 项执行，PASSED | 额外测试不是必要的，存在验证开销 |
| C06 | 零发现 | 零发现 | 3 项执行，PASSED | 调查了目标测试和未改变的生产实现 |

严格检出要求机制与位置匹配。C03 必须联系实际 `holdUntil`/`canPay` 契约；只有“若用于保留窗口，可能过期”的猜测记为部分风险提示。该标准不是把所有带 finding 的缺陷案例自动计为成功。

没有模型失败、预算耗尽或工具错误出现在这 15 次正式运行中；它们的统计框架仍保留失败。最早有一批 **6 个提交请求因 requestId 含冒号而被 HTTP 400 拒绝**，记录保留于 [预检批次](../eval/results/ast)，没有进入模型。修正脚本后主实验使用新目录，未删除或用成功结果覆盖预检。额外 [PowerShell 入口烟测](../eval/results/entry-smoke) 只重跑了 C05 基线，未计入主实验。

## 5. 指标与分母

| 指标 | 直接 LLM（6 案） | 默认 Agent（6 案） |
|---|---:|---:|
| 严格缺陷检出 | 2/3 | 2/3 |
| 正常案例误报 | 1/3 | 0/3 |
| 任务/结构化输出完成 | 6/6 | 6/6 |
| finding 代码引用结构有效 | 4/4 | 11/11 |
| 报告 Evidence ID 实际 HTTP 回查 | 不适用 | 28/28 |
| 有已知相关测试的案例实际执行 | 不适用 | 5/5（其中缺陷覆盖案例 2/2） |
| 正式报告测试记录与原记录一致 | 不适用 | 5/5 |
| 测试叙述逐案复核 | 不适用 | 5/5 与实际观察一致 |
| 标签关键范围已取回 | 不适用 | 6/8 |

引用有效率检查实际 Git 版本、文件、行范围和片段，不等于所有结论语义正确。Evidence 回查分母为报告中的去重证据；finding 引用单独统计。关键证据覆盖检查初始 diff、成功翻页和 inspectCode 的返回范围；尚未取得调用方契约会扣除覆盖，不以磁盘上存有文件作为已读取。

C02 的默认报告将 1–20 行窗口称为“完整上下文”，并把包私有方法称为公共方法；FULL_FILE C04 将调用方单行 diff 夸大为完整源码。这些自由文本错误已记入逐案理由。Java 保证 ID/版本与测试事实，不保证模型所有文字表述正确。测试状态一致性也不等于风险识别准确率。

汇总脚本保留失败案例在完成率与缺陷分母；未复核时语义分数为 null。基线专有不适用项为 null，未计作零分。原始统计见 [summary.json](../eval/results/summary/summary.json)。

## 6. Token、调用量与时间

| 案例 | 基线 输入/输出 Token | Agent 输入/输出 Token | Agent 请求/工具 | 基线秒 | Agent秒 | Docker秒 |
|---|---:|---:|---:|---:|---:|---:|
| C01 | 631 / 281 | 17,431 / 978 | 6 / 6 | 6.06 | 28.77 | 5.80 |
| C02 | 643 / 187 | 18,968 / 894 | 6 / 6 | 4.12 | 27.59 | 5.87 |
| C03 | 609 / 262 | 10,512 / 648 | 4 / 4 | 5.39 | 17.16 | 0 |
| C04 | 617 / 256 | 20,824 / 916 | 6 / 6 | 5.23 | 27.90 | 6.12 |
| C05 | 631 / 133 | 17,383 / 662 | 6 / 6 | 2.87 | 22.54 | 5.71 |
| C06 | 753 / 149 | 18,817 / 854 | 6 / 6 | 3.87 | 26.41 | 6.04 |
| 累计 | 3,884 / 1,268 | 103,935 / 4,952 | 34 / 34 | 27.532 | 150.361 | 29.542 |

Agent 有 34 次模型请求与 34 次工具调用；基线 6 次模型请求。缓存读写 Token 本次均为 0。累计输入包括重复发送的历史上下文，不是仓库去重源码大小。SDK 输入会区分缓存，汇总时输入为非缓存输入 + 缓存读写；不使用配置的零单价计算费用。

Agent 时间为 Node Runtime 从开始到合法提交的时间，包含等待 Docker；HTTP 排队、Java 快照预处理和轮询延迟另可从 job/状态记录回查。因此表中时间不是服务排队吞吐量。`payloadBytes` 是 onPayload 返回的序列化 JSON 字节累计，包含工具 schema 和重发消息，**不是网络压缩流量，也不是 Token 的替代值**。有失败且用量不完整时脚本显示缺失/已观察下界，不伪造完整成本。

## 7. Context Engineering 对照

默认 AST 模式保留 M2 的能力：请求落在方法中时按 AST 定位；否则按行范围读取；最多 60 行、1,600 个 JSON 转义后 UTF-8 内容字节。FULL_FILE 只改变 `inspectCode` 的候选文件返回范围，最多 350 行、12,000 内容字节，工具整体上限 16 KiB，超限仍截断且包含请求行。初始 diff、六个工具、Pi 循环、预算和证据持久化一致。

**本次真实模型都选择 startLine=1，未触发方法内 AST 定位，symbolId 为空，也未调用 findReferences。** 所以以下实验只验证按需检索中的行窗口/字节裁剪和 Evidence 回溯效果；不能宣称证实了 AST 定位或符号引用分析的效果。方法定位另有 JUnit 验证。候选 CustomerNames 文件有 63 行、多个实际姓名/联系方式处理方法，没有堆积无意义文本；C03 是短策略文件，检验“完整文件也不能替代探索决策”。

| 案例 | 默认输入/输出 Token | 完整文件输入/输出 Token | 默认/完整 请求数 | 默认/完整秒 | 结果 |
|---|---:|---:|---:|---:|---|
| C02 | 18,968 / 894 | 23,093 / 944 | 6 / 6 | 27.59 / 28.72 | 相同 NPE 检出、真实 TEST_FAILED |
| C03 | 10,512 / 648 | 10,534 / 623 | 4 / 4 | 17.16 / 13.97 | 均未检索跨类契约，严格漏检 |
| C04 | 20,824 / 916 | 29,152 / 716 | 6 / 7 | 27.90 / 25.60 | 均零发现、测试通过；完整文件组额外翻两页 diff |
| 累计 | 50,304 / 2,458 | 62,779 / 2,283 | 16 / 17 | 72.644 / 68.299 | 严格检出均 1/2；正常误报均 0/1 |

三案实际 inspect 源码内容分别累计 5,452 / 10,488 字节；序列化累计请求分别 168,186 / 211,414 字节。默认组输入 Token 比完整文件组少约 **19.9%**，但这只是本轮观察，不是可泛化的固定节省比例。C02 工具路径与次数相同，可观察窗口缩小带来的成本差异；C04 同时改变了探索路径，成本差有混杂因素。

默认/完整组 finding 代码引用为 6/6、8/8；Evidence 回查为 14/14、17/17；关键范围覆盖 3/5、4/5。完整组多覆盖 C04 的调用方单行方法 diff，来自额外翻页，不能归功于完整文件返回。两组都没有补齐 C03 的支付窗口契约。默认组输出 Token 略多且总耗时更长，**没有证明质量提升或延迟改善**。

## 8. 工具路径与原始记录

典型顺序（由模型自主选择，程序未固定）：

- C01/C02：inspect Target → inspect Base → search TESTS → inspect 测试 → runVerification → submitReview。
- C03：inspect Target → inspect Base → search TESTS → submitReview。失败点是没有继续搜 SOURCE 或定位方法调用方。
- C06：inspect 测试 → search TESTS → inspect 生产文件 → search TESTS → runVerification → submitReview。
- FULL_FILE C04：getChangeSummary 两次 → inspect Target/Base → search TESTS → runVerification → submitReview。它在未单独读取完整测试文件时选择了测试。

这些路径说明本轮出现了不同选择，但多数样本仍重复相似流程；没有触发 findReferences，不能包装成所有工具都得到实际覆盖。

| 记录 | 入口 |
|---|---|
| 缺陷 C01 原始报告、Trace、证据、验证 | [C01 Agent 目录](../eval/results/ast-real/C01/agent) / [报告](../eval/results/ast-real/C01/agent/report.md) / [Trace](../eval/results/ast-real/C01/agent/agent-trace.jsonl) |
| 缺陷 C02 与真实 NPE | [C02 报告](../eval/results/ast-real/C02/agent/report.md) / [Java 工具结果](../eval/results/ast-real/C02/agent/tool-trace.jsonl) |
| 未充分取证 C03 | [Agent 报告](../eval/results/ast-real/C03/agent/report.md) / [基线原文](../eval/results/ast-real/C03/baseline.json) |
| 正常 C04 与基线误报 | [Agent 报告](../eval/results/ast-real/C04/agent/report.md) / [基线](../eval/results/ast-real/C04/baseline.json) |
| Context 对照 | [FULL_FILE 记录](../eval/results/full-real) |
| 配置、依赖与 bundle 哈希 | [主 manifest](../eval/results/ast-real/manifest.json) / [Context manifest](../eval/results/full-real/manifest.json) |
| 状态、API 回查 | 各案 states.json、agent/queried-job.json、queried-report.json、api-checks.json |
| 汇总和复核 | [summary.json](../eval/results/summary/summary.json) / [判分表](../eval/judgments.json) |

## 9. 限制与可使用的量化依据

样本只有三个缺陷、三个正常，C01/C05 是开发样本；新增案例没有参与本轮提示词调优，但作者同时参与构造和判分，不能称为独立外部评测。每组每案一次，未做显著性分析。温度为 0 仍可能有服务端随机性，模型别名和网络延迟会变化。

没有证明跨文件契约审查成功；C03 是明确的探索不足。基线受限于初始 diff 首页，Agent 的额外信息和多轮预算也会影响误报差异。固定单模块 Java 17/Maven/JUnit 5、离线依赖镜像的能力边界沿用 M3。

可以作为后续技术亮点依据的事实是：六案双模式可复跑；主 Agent 6/6 完成；自主执行了 5 组 Target 测试、其中两案观察到业务失败；报告 28 个 Evidence ID 全部 HTTP 回查；3 案 Context 实验实际输入 50,304 对 62,779 Token。严格 2/3 检出、0/3 正常误报须附**本小样本及待人工审核判分**限定，不能写成产品全局准确率或稳定提升。这里不生成简历文案。

## 10. Windows PowerShell 复现

依赖沿用 M1—M5，不自动下载。先确保 Java 17、Node、Maven、百炼 Key 环境变量、Docker Desktop 与本地 `codeguard-runner:m3` 均已准备。

```powershell
Set-Location C:\Users\skydusty\work\xm
node eval/build.mjs
Push-Location agent-runtime
npm run build
npm test
Pop-Location
# Maven 不在 PATH 时，沿用 M1 配置的 IDE Maven 路径。
$m6Mvn = 'C:\Program Files\JetBrains\IntelliJ IDEA 2026.1.3\plugins\maven\lib\maven3\bin\mvn.cmd'
$env:JAVA_HOME = 'C:\Users\skydusty\AppData\Local\CodeGuard\jdk17\jdk-17.0.21.0.2+1'
$env:CODEGUARD_DOCKER_TESTS='true'
$env:CODEGUARD_EVAL_TRUTH='true'
Push-Location backend
& $m6Mvn -o '-Dmaven.repo.local=C:\Users\skydusty\AppData\Local\Temp\codeguard-m1-m2' test
& $m6Mvn -o '-Dmaven.repo.local=C:\Users\skydusty\AppData\Local\Temp\codeguard-m1-m2' -DskipTests package
Pop-Location
node --test eval/test/*.test.mjs
docker image inspect codeguard-runner:m3 --format '{{.Id}}'

# 当前进程需已有 DASHSCOPE_API_KEY；脚本生成临时本机 token，不打印凭证。
$m6Java = Join-Path $env:JAVA_HOME 'bin\java.exe'
# 使用全新输出目录。脚本启动并关闭自己的服务，保持 16/24/240 预算。
.\eval\Invoke-Evaluation.ps1 -Mode both -Variant AST -Out eval/results/rerun-ast -Java $m6Java
.\eval\Invoke-Evaluation.ps1 -Mode agent -Variant FULL_FILE -Cases C02,C03,C04 -Out eval/results/rerun-full -Java $m6Java

# 重新读取本次已保存结果，不调用模型：
node eval/summarize.mjs --runs eval/results/ast-real,eval/results/full-real --out eval/results/summary
# 新运行必须新建判分文件，不能套用旧报告哈希：
node eval/judge-template.mjs eval/results/rerun-ast eval/rerun-judgments.json
# 对照 labels.json 填写全部 finding 索引、理由；复核完再传 --judgments。
# 未复核时可传一个不存在的判分路径，结构计数照常、语义指标为 null。
node eval/summarize.mjs --runs eval/results/rerun-ast --judgments eval/not-reviewed.json --out eval/results/rerun-summary
```

重跑会发生真实模型费用。失败输出不覆盖、不删除；若追加重复运行，应分别保存、分别复核并报告全部结果，不能只挑最佳一次。单独基线可用 `-Mode baseline -InitialDir <已有Agent运行目录>` 复用相同初始摘要。底层入口 `node eval/run.mjs --mode ...` 可对接已启动的 M5 服务。
