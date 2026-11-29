# CodeGuard CR 强化实现与验证记录

实现与真实运行：2026-11-21；收尾核对：2026-11-22。依据已确认的 [强化方案](./CodeGuard-CR核心亮点强化方案-待审核.md)。本轮实现单 Agent 的跨文件契约调查与风险依据结构化，保留 Pi 原生 Loop、六工具、原 Docker Runner 和 Workflow。

## 1. 实际完成的能力

- 新增两个固定策略：`m6-v1` 原提示词保持不变，`contract-v1` 增加变更行定位、按需调用方调查、反证、测试选择与停止规则。
- 服务端通过 `CODEGUARD_REVIEW_STRATEGY` 选择，默认 `contract-v1`。模型工具参数不能更改策略，也不能提供任意提示词路径。
- 新策略 finding 必须带 `rationale`，说明触发条件、预期行为、实际行为和不确定性；Java 检查结构、长度及原有证据/验证绑定。
- 记录实际提示版本、提示 SHA-256 和工具定义 SHA-256，启动上下文保留策略；评测校验真实服务策略与预期匹配。
- 新建 C07—C10 独立 Git 夹具、Git bundle、标签与双版本测试记录。保留 C03 的开发案例身份，完成 19 次真实策略对照/回归。

**没有新增业务工具，没有自动执行六步调查。** 新策略允许用 SOURCE 检索回退、允许无直接测试的静态审查，也允许语义等价改动不运行测试。C05/C06 的新策略实际选择了静态结束。

## 2. 核心源码与职责

| 文件 | 实际变更 |
|---|---|
| [review-prompt.ts](../agent-runtime/src/review-prompt.ts) | `reviewStrategy` 返回服务端固定提示；原 `reviewPrompt` 文本保留，新策略追加通用调查规则，不含案例名、答案或 testId。 |
| [review-tools.ts](../agent-runtime/src/review-tools.ts) | `toolsForStrategy` 为新策略添加 rationale schema；仍是六工具，旧策略保持原定义。 |
| [full-review.ts](../agent-runtime/src/full-review.ts) | 读取启动策略，使用对应提示与 schema；`review_start` 写实际版本/哈希；继续复用 `new Agent`、原钩子与预算。 |
| [ReviewSession.java](../backend/src/main/java/io/codeguard/ReviewSession.java) | 服务端策略校验；新策略强制风险依据四字段均非空且不超过 800 字符；原任务/提交/证据/验证校验不变。 |
| [ReviewReport.java](../backend/src/main/java/io/codeguard/ReviewReport.java) | 新增简单 Rationale record，保存在 finding，Markdown 放在模型分析区。旧 finding 缺该字段可读为 null。 |
| [AgentProcess.java](../backend/src/main/java/io/codeguard/AgentProcess.java)、[ReviewWorkflow.java](../backend/src/main/java/io/codeguard/ReviewWorkflow.java)、[M4ReviewTools.java](../backend/src/main/java/io/codeguard/M4ReviewTools.java) | 启动前从服务端选定策略，随启动 JSON 传 Node；M4 调试与 M5 异步入口均可选择。 |
| [eval/run.mjs](../eval/run.mjs)、[Invoke-Evaluation.ps1](../eval/Invoke-Evaluation.ps1) | 支持策略与独立案例清单；包装器同时设置服务和评测策略，避免运行后版本不一致。 |
| [eval/contract](../eval/contract) | 构建/恢复夹具、真实服务启动、事实汇总、语义判分草案及离线产物核对。 |

JGit、JavaCodeIndex、M2Review、EvidenceStore、VerificationRunner、SurefireReports 的生产实现没有重写。R1 通过现有工具确认方法定位、RESOLVED 调用及邻近契约读取可用。

## 3. 数据与调用链

```mermaid
sequenceDiagram
    participant E as 评测/用户
    participant J as Java Workflow/Session
    participant P as Node/Pi/Qwen
    participant G as Git/AST/Evidence
    participant D as Docker Runner
    E->>J: POST /reviews 仓库与两个Commit
    J-->>E: 202 reviewId
    J->>P: stdin：初始diff、策略、16/24/240预算
    loop 模型按证据选择行动
        P->>J: 本机HTTP：inspect/search/references
        J->>G: 绑定提交取证并落盘
        G-->>J: 片段、范围、Evidence ID
        J-->>P: HTTP工具结果进入Pi上下文
    end
    opt 已有测试能检验风险
        P->>J: runVerification(testId,假设,证据)
        J->>D: 复用固定隔离命令，只运行Target
        D-->>J: 真实结果与verificationId
        J-->>P: HTTP验证结果
    end
    P->>J: submitReview(findings+rationale+IDs)
    J-->>P: 校验后接受候选
    P-->>J: 正常退出与成功统计
    J->>J: 发布正式报告，任务COMPLETED
    E->>J: GET report/evidence/verification
```

Java 核实的是来源、版本、实际读取范围和运行记录；rationale 仍是模型的业务分析。P1 的 Java 事实摘要、`diffEvidence`、`codeCoverage` 和未核实 `agentAnalysis` 分区保持。**rationale 非空不等于业务判断已被证明。**

历史报告 GET 继续以 JsonNode 读取原文件，不按新模板重渲染。旧模型提交可通过 `m6-v1` 使用原 schema；新策略必须给 rationale。测试覆盖旧报告反序列化，不声称已批量迁移历史 JSON。

## 4. 自动化验证

| 验证 | 真实结果 | 产物 |
|---|---|---|
| C03 确定性工具链、rationale/旧报告兼容、非法策略 | 3 项通过 | [ContractReviewTest](../backend/src/test/java/io/codeguard/ContractReviewTest.java)、[定向日志](../eval/contract/validation/targeted-tests.log) |
| 后端离线 verify，启用 Docker 和新夹具真值 | **75 项，0失败/错误/跳过**；jar 打包成功 | [完整日志](../eval/contract/validation/backend-verify.log) |
| TypeScript 编译 | 通过 | [编译日志](../eval/contract/validation/typescript-build.log) |
| Node 回归 | **11/11**，含策略 schema、真实提示哈希和非法策略 | [日志](../eval/contract/validation/node-tests.log) |
| 原统计3项 + 新汇总回归3项 | **6/6**，覆盖失败分母、缓存计数、前缀行与失败任务不计检出 | [日志](../eval/contract/validation/eval-tests.log) |
| 打包 jar HTTP 冒烟 | 202、COMPLETED、report 200、同请求同 ID、错误 token 401、冲突 409 | [结果](../eval/contract/validation/jar-smoke/result.json) |
| 19 轮产物离线核对 | 报告/查询/证据文件/Commit/统计/验证一致；102 个证据匹配 | [审计 JSON](../eval/contract/validation/result-audit.json) |
| jar 与实际运行版本、历史完整性 | 60 个生产 class 与实验哈希一致；574 个历史文件内容未变 | [完整性记录](../eval/contract/validation/artifact-integrity.json) |

75 项不包含会重写旧真值的 `M6FixtureTruthTest`。包含新 `ContractFixtureTruthTest` 的 4 项动态测试，实际执行 8 次 Base/Target Docker 构建。M1—M5、P1 的已有回归继续通过；旧 M6 固定结果按文件和哈希回查，没有重新跑旧付费评测。

本轮先增加测试，但 Java 测试最初被环境依赖阻塞，未获得旧业务实现的有效 red 日志，不能声称完整 Java red/green 已执行。Node 策略测试先失败，修正 SDK 上下文访问方式并实现策略后通过。后端主要正确性依据是最终实际测试与真实调用记录。

jar 冒烟使用 Base=Target，走无 Java 变更分支，不花模型额度，不代替 19 次真实 Agent 审查。

## 5. 真实模型与测试结果

19 次 Qwen 审查均完成：C03 每策略三次共 6 次；四个新案例每策略一次共 8 次；旧五案新策略回归 5 次。语义判分是有理由、绑定报告哈希的 Codex 辅助草案，仍需项目作者确认，不是独立盲评。

- C03：新策略三次均取得真实调用方并解释零支付窗口；旧策略一次取得调用方、两次只作条件式猜测。没有相关测试，均为静态审查。
- C07/C08：新策略取得实际调用方并分别观察到断言失败、NPE；旧策略只提示泛化的资源/空值可能性，按机制和位置标准不计严格检出。
- C09：两个策略都误报。新策略已看到生产入口显式覆盖为 30，仍把未来假想调用列为风险。**不据此调 Prompt 后重算成绩。**
- C10：两策略均零发现、选测通过。
- C01/C02：新策略观察到已有测试失败；C04 零发现且测试通过；C05/C06 零发现并自主选择不测。

完整逐案、Token、时间及证据链接见 [CR 策略对照报告](./CodeGuard-CR策略对照报告.md)。

特别限制：5 次 findReferences 尝试中仅 C02 的一次得到有效 symbolId 并成功返回 RESOLVED；其余 4 次被拒绝，后续通过 SOURCE 搜索等继续。全部成功 inspect 中只有一次方法定位非空。当前不能宣传稳定依靠 AST/引用查询完成跨类审查；实际跨文件收益主要来自 SOURCE 按需取证。确定性测试证明工具可用，模型可靠使用仍待改进。

## 6. 原始材料位置

- [pilot-live](../eval/contract/results/pilot-live)：2 次 C03 试跑，原始报告、Trace、状态、API 回查和判分。
- [frozen-live](../eval/contract/results/frozen-live)：其余 17 次；freeze、实际 dist/classes 哈希、各组独立服务与数据目录。
- [新案例真值](../eval/contract/truth)：8 份最终 Base/Target 结果；评测标签建立过程，在线仍只测 Target。
- [cases](../eval/contract/cases.json)、[labels](../eval/contract/labels.json)、[coverage](../eval/contract/coverage.json)、[bundle](../eval/contract/fixtures.bundle)：输入与标签分离，模型执行入口不读取标签。

为在用户补齐 Maven 插件期间继续工作，19 次真实审查以 Java 17 已编译 classes 加现有 jar 的锁定依赖启动真实服务，未使用 Mock。已保存实际 class/dist 哈希。随后标准 Maven verify 和 jar HTTP 冒烟通过，60 个 class 与实验一致。后续复现默认直接运行新 jar，无需该临时 classpath。

## 7. PowerShell 复现

在项目根目录，已有凭证通过当前进程环境配置，不写入命令、源码和日志。Docker Desktop 需就绪。以下测试不在宿主执行夹具 Maven：

```powershell
Set-Location 'C:\Users\skydusty\work\xm'
$env:JAVA_HOME = 'C:\Users\skydusty\AppData\Local\CodeGuard\jdk17\jdk-17.0.21.0.2+1'
$crMaven = 'C:\Program Files\JetBrains\IntelliJ IDEA 2026.1.3\plugins\maven\lib\maven3\bin\mvn.cmd'
$env:CODEGUARD_DOCKER_TESTS = 'true'
$env:CODEGUARD_CONTRACT_TRUTH = 'false' # 普通回归复用已存真值
$env:CODEGUARD_EVAL_TRUTH = 'false'
& $crMaven -o -B -ntp '-Dmaven.repo.local=C:\Users\skydusty\work\xm\.maven-repository' -f backend/pom.xml '-Dtest=*,!M6FixtureTruthTest' verify
Push-Location agent-runtime
npm.cmd run build
npm.cmd test
Pop-Location
node --test eval/test/*.test.mjs
node eval/contract/build.mjs # 已有输入只核验/从bundle恢复
node eval/contract/verify-results.mjs # 离线核对本轮留存结果
```

普通测试若未启用 `CODEGUARD_CONTRACT_TRUTH`，新真值动态测试会跳过，所以不要把这条复现命令的数量照抄为本轮的 75。需要重建新真值时将其设为 true；会重写新 truth 目录，先另行保存已有产物。始终不要启用旧 `CODEGUARD_EVAL_TRUTH` 覆盖 M6 历史记录。

以下命令会真实调用模型；必须使用新的输出目录。相对路径均从项目根执行：

```powershell
$env:CODEGUARD_JAVA = "$env:JAVA_HOME\bin\java.exe"
Remove-Item Env:CODEGUARD_JAVA_CLASSPATH -ErrorAction SilentlyContinue
node eval/contract/execute.mjs pilot eval/contract/results/my-pilot
node eval/contract/execute.mjs remaining eval/contract/results/my-comparison
node eval/contract/summarize.mjs eval/contract/results/my-comparison
```

pilot 两次、remaining 十七次。新运行没有语义判分时只输出事实，不能直接复用旧 judgments（已绑定原报告哈希）。作者按真实机制分类后再向 summarize 传相应新判分文件。

日常服务使用 `CODEGUARD_REVIEW_STRATEGY=contract-v1`；需要旧策略对照时显式设 `m6-v1`。PowerShell 包装器支持 `-Strategy` 并同步设置服务/评测端。

## 8. 环境修复与剩余限制

排查过四个环境问题：旧 JDK 8 导致 record/switch 编译错误；用户粘贴命令导致缓存路径成为 xm.maven-repository；测试插件尚未下载；Windows PowerShell 5.1 把无 BOM 中文字符串误读。复用已下载缓存、显式指定 JDK17，并提供纯 ASCII [prepare-cr.ps1](../scripts/prepare-cr.ps1)。依赖下载由用户执行；之后验证使用离线 Maven。一次测试类加载失败发生在用户与助手并发操作编译目录时，单独重跑通过；不把它记为业务缺陷。

仍保留 C09 误报、符号 ID 使用不稳定、模型严重程度偏高、额外 Token/时间、有限 Java/JUnit 支持和单机恢复限制。不增加 Ontology、向量 RAG、多 Agent、生成测试或在线双版本执行。

本轮实现与运行结束，语义人工确认待作者完成；没有自动改写最终简历或生成新的学习手册。
