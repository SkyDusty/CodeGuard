# CodeGuard 技术方案设计

调研日期为 2026-11-10。本版按审核意见收敛通信、Runner 与工作流，并把真实工具回调提前到 M1。Pi API、依赖版本及容器能力已对照上游资料。真实模型往返和 Docker 运行分别在 M1、M3 验证。

## 1. 项目定位与目标

CodeGuard 面向 Java 后端与 AI 应用开发校招。输入本机 Java Git 仓库、Base Commit 和 Target Commit，比较两个提交树，由 Agent 决定还需要读什么、哪些调用方值得看、哪些已有测试能检验风险，最后生成可定位到提交与行号的报告。用户可沿报告追到代码片段、实际选择的测试和工具记录。

验收时应能看到两类有实质区别的工具决策。例如，跨类的边界条件修改引出调用方和边界测试，纯重命名则可能只需核对使用点与少量证据。Java 固定的是输入、工具边界和交付契约，具体探索路径由模型根据前一步结果决定。

## 2. 技术调研与选型结论

### 2.1 推荐技术栈

| 模块 | 推荐 | 采用理由与简化选项 |
| --- | --- | --- |
| Agent | TypeScript、Node.js 24 LTS、Pi Agent Core 与 Pi AI 1.5.1 | 复用模型适配、Agent Loop、工具调用、消息和事件。依赖本地安装并锁定，工具 schema 可直接写 JSON Schema。 |
| 模型 | 百炼 OpenAI 兼容 Chat Completions，首选 `qwen3.6-plus` 非思考模式 | 支持自定义函数调用，可用已有云端 API。按工作空间配置 endpoint 与模型 ID。评测优先用账户可调用的固定快照。 |
| Java 服务 | Java 17、Spring Boot 3.5.x Web、Jackson | 为 CLI 提供异步提交、状态及报告查询。Java 17 符合 3.5 系列要求。纯 CLI 可省去 HTTP，但会把后台服务生命周期交给外部 shell。 |
| Git | `org.eclipse.jgit:org.eclipse.jgit` 7.8.1 系列 | 直接读提交、树、blob 和 diff，避免调用 Git 命令后再解析 stdout。7.8 分支编译目标为 Java 17，实施时锁定 Maven Central 完整版本号。 |
| 代码分析 | `com.github.javaparser:javaparser-symbol-solver-core:3.28.2` | 包含 JavaParser AST 和 SymbolSolver。先实现方法边界与文本检索，再增加项目内有限的符号解析。 |
| 测试 | Maven 3.9.x、JDK 17、JUnit 5、Surefire 3.x | CodeGuard 自身用 JUnit 验收，样例仓库也采用 JUnit 5。测试 Runner 调用镜像里的 Maven，按测试类筛选。 |
| 沙箱 | 本机 Docker Linux 容器，Windows 优先 Docker Desktop 的 WSL 2 后端 | 容器约束网络、挂载、进程与资源。使用固定镜像和离线依赖集，降低演示失败率。 |
| 任务与存储 | 显式状态转换、两个有界执行器、任务目录内 JSON / JSONL | 单服务实例和按 ID 查询只需要原子文件发布及追加日志。首版省去 PostgreSQL、Spring JDBC 与外部队列。 |
| 操作与评测 | CLI、JSONL Trace、JUnit、一个评测入口 | 同一条真实审查链路服务于手动演示与样本评测。CLI 可先由 curl 调用本地 API，封装为 `submit/status/report` 命令放在最后。 |

依赖核对见 [Node.js 发布表](https://nodejs.org/en/about/previous-releases)、[Spring Boot 3.5 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html)、[JGit 7.8.1 发布](https://projects.eclipse.org/projects/technology.jgit/releases/7.8.1)、[JGit 7.8 POM](https://github.com/eclipse-jgit/jgit/blob/stable-7.8/pom.xml)、[JavaParser 3.28.2 发布](https://github.com/javaparser/javaparser/releases/tag/javaparser-parent-3.28.2)、[JavaParser Maven 坐标](https://central.sonatype.com/artifact/com.github.javaparser/javaparser-symbol-solver-core/3.28.2)。

### 2.2 Pi SDK 实际边界

- 当前上游是 `earendil-works/pi`。本方案核对 **v1.5.1**。后续在 Runtime 目录执行 `npm install --save-exact @earendil-works/pi-agent-core@1.5.1 @earendil-works/pi-ai@1.5.1`，提交 lockfile，再用 `npm ci` 重建。两包为 ESM，要求 Node.js ≥ 22.19.0。工具可用 JSON Schema，需要类型推导时再直接添加同版本的 `@earendil-works/pi-schema`。旧教程的包作用域和全局模型 API 与本方案锁定版本可能不同。 [Pi 发布说明](https://github.com/earendil-works/pi/releases/tag/v1.5.1) · [Agent Core 包清单](https://github.com/earendil-works/pi/blob/v1.5.1/packages/agent/package.json) · [Pi AI 包清单](https://github.com/earendil-works/pi/blob/v1.5.1/packages/ai/package.json)
- 使用 `Agent`，在 `initialState` 提供系统提示、模型及 `AgentTool[]`，传入 `streamFn`。工具提供 `name/label/description/parameters/execute`，执行器把经 Java 校验的结果映射成 `content` 与 `details`。通过 `prompt()` 启动循环，`subscribe()` 获取 `message_end`、`tool_execution_start/end`、`turn_end` 等事件。用 `toolExecution: "sequential"` 串行执行，利用 `beforeToolCall` 管控预算，必要时通过 `finishTurn` 结束循环。工具失败通过 Pi 的错误结果回传。 [Agent Core 文档与工具接口](https://github.com/earendil-works/pi/blob/v1.5.1/packages/agent/README.md)
- MVP 的 Session 是每任务一个内存 `Agent` 实例。Agent Core 的 `sessionId` 用于提供方缓存关联，运行状态在内存中。另一个包 `@earendil-works/pi-coding-agent` 提供 `createAgentSession()`、`SessionManager`、会话 JSONL、历史分支及 compaction，也有 CLI RPC。选 Agent Core 可直接构建封闭工具列表，省去 Coding Agent 的资源发现、默认工具和扩展生命周期。 [Coding Agent SDK](https://github.com/earendil-works/pi/blob/v1.5.1/packages/coding-agent/docs/sdk.md) · [Coding Agent RPC](https://github.com/earendil-works/pi/blob/v1.5.1/packages/coding-agent/docs/rpc.md)

### 2.3 Qwen 接入与兼容性门槛

百炼官方支持 Qwen3.6-Plus 的 Function Calling，文档提供 OpenAI 兼容的 `tools → tool_calls → role=tool + tool_call_id` 往返。选择账户所处地域和工作空间对应的 `/compatible-mode/v1` base URL，模型端点拼接 `/chat/completions`。首选 `qwen3.6-plus`，可用时把评测固定到 `qwen3.6-plus-2026-04-02`，实际可用性由账户验证。 [百炼 Function Calling](https://help.aliyun.com/zh/model-studio/qwen-function-calling) · [Chat API 与地域](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) · [模型列表](https://help.aliyun.com/zh/model-studio/text-generation-model/)

Pi 侧用 `createModels()`、`createProvider()` 与 `openAICompletionsApi()`（从 `@earendil-works/pi-ai/api/openai-completions.lazy` 导入）。声明 `Model<"openai-completions">`，配置模型 ID、`baseUrl`、文本输入、窗口和输出上限等元数据，通过 `envApiKeyAuth` 从 `DASHSCOPE_API_KEY` 取凭证。将 provider 注册到 `Models`，Agent 的 `streamFn` 调用 `models.streamSimple` 并保留 SDK 传入的信号和选项。接入层通过已核对的 `onPayload` 返回包含顶层 `enable_thinking: false` 的请求。Qwen3.6-Plus 使用百炼当前推荐的 `compat.maxTokensField = "max_completion_tokens"`，较旧的备用模型按实际契约选字段。关闭 developer role 和 reasoning effort，使用默认 auto 工具选择。串行执行由 Runtime 保证，即使模型同轮给出多个调用也逐个处理。 [Pi AI 自定义 Provider 与兼容项](https://github.com/earendil-works/pi/blob/v1.5.1/packages/ai/README.md#custom-providers) · [Pi Chat 适配器源码](https://github.com/earendil-works/pi/blob/v1.5.1/packages/ai/src/api/openai-completions.ts#L343) · [百炼 Chat API](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions)

M1 用真实百炼 SSE 调用驱动 Pi，再由 Pi 通过 HTTP 调用返回合成数据的 Java 工具。模型下一轮需消费 Java 返回值。遇到 400 时对照同账号的最小 Chat 请求与 Pi 实际请求字段，集中调整 provider。首选模型不可用时，用同地域支持 Function Calling 的 `qwen-plus` 重跑验收。评测中用量缺失记为 unknown。

### 2.4 进程划分与通信选择

| 路线 | 学习与面试价值 | 成本 | 结论 |
| --- | --- | --- | --- |
| Pi Runtime + Java | 同时展示成熟 Agent SDK 集成、Java 静态分析、任务调度与沙箱生命周期 | 两套构建环境和一个内部 HTTP 入口 | 推荐。Java 是唯一服务，Node 是随审查任务启动的子进程。 |
| Pi / Node 单栈 | 最快做出工具调用原型 | Java AST 能力仍需调用外部工具或改用文本近似，后端深度较弱 | 适合纯 Agent 演示。 |
| Java 实现 Agent | 部署单进程，Java 技术栈统一 | 自写会重复流式工具参数处理、循环、消息规范与取消。Java Agent 框架可减轻成本，但会改变 Pi 项目定位 | 适合以后决定取消 Pi 依赖的情况。 |

| 通信方案 | 实现成本 |
| --- | --- |
| 精简双向 JSONL IPC | 省端口。即使每次只执行一个工具，也需要帧解析、关联调用与回执，并协调进程等待、stdout 和 stderr。 |
| 本机 HTTP 工具回调 | 复用 Spring MVC、Jackson 和 Node 原生 `fetch`。增加一个内部入口和本地 token 校验，请求、响应和超时由现有 HTTP 能力处理。 |

**选本机 HTTP 回调。** Java 用 `ProcessBuilder` 启动每任务一个 Node 子进程，把 `reviewId`、初始摘要和截止时间作为一份 JSON 写入 stdin 后关闭。Node 不监听端口。每个 `AgentTool.execute` 调用同一个 Spring Boot 服务的 `POST /internal/reviews/{id}/tools/{name}`，请求体只含 SDK 的 `callId` 与业务参数 `args`。`callId` 用于 Trace，HTTP 本身负责匹配响应。固定工具名和任务 ID 来自 Runtime，Java 校验当前任务、工具名与业务参数，返回 JSON 结果或可读的错误。Java 和 Node 复用本机访问 token，地址固定为 `127.0.0.1`。

Java 等待 Node 进程退出。收到有效 `submitReview` 且 Node 正常退出后发布报告。失败用退出码和简短日志表示。stdout 可重定向到文件，退出后一次读取运行统计，stderr 只记简短诊断。无需为工具回执读写进程管道。HTTP 回调串行执行，短工具快速返回，测试回调等待有界测试执行器的结果。HTTP 等待上限覆盖单次测试预算，并受任务截止时间约束。 [Spring MVC 请求体](https://docs.spring.io/spring-framework/reference/6.2/web/webmvc/mvc-controller/ann-methods/requestbody.html) · [Node fetch](https://nodejs.org/api/globals.html#fetch)

## 3. 功能范围

| MVP | 后续增强 | 暂缓 |
| --- | --- | --- |
| 操作者登记的本机常规 Git 仓库，输入两个已存在的完整提交 SHA。分析 UTF-8 Java 17 源码与测试，兼顾 POM/配置变更提示。 | HTTPS 公共仓库导入、Maven 多模块、构建兼容白名单扩展。 | 私库鉴权平台、远程任意 URL、GitHub PR 评论和 Web UI。 |
| 标准单模块 Maven 项目，`src/main/java`、`src/test/java`，JUnit 5 已有测试类。运行 Target 的少量候选测试。 | 同一已有测试在 Base/Target 的成对验证、测试方法粒度、更多构建工具。 | 自动改代码、生成测试、执行自定义命令、外部数据库/网络集成测试。 |
| 只读取证、结构化报告、按 ID 查询和 JSONL Trace。 | 若出现跨任务筛选、多人提交或事务需求，再引入 SQLite 或 PostgreSQL。 | 向量 RAG、长期 Memory、插件平台、分布式执行、自动续跑。 |

首版只处理允许送往百炼的仓库。建议使用自建或公开演示仓库，配置登记时显式允许发送受限代码片段。无法适配标准布局或离线依赖集时仍可做静态审查，报告记录验证受限原因。所有 MVP 演示样例均应满足支持条件。

## 4. 系统总体架构

```mermaid
flowchart LR
    CLI["CLI"] -->|"本机 HTTP"| API["Spring Boot API"]
    API --> WF["ReviewWorkflow<br/>有界审查队列"]
    WF --> GIT["JGit 与提交快照"]
    WF -->|"启动子进程，传入初始摘要"| PI["Node 子进程<br/>Pi Agent Core"]
    PI <-->|"Chat Completions SSE"| QW["百炼 Qwen"]
    PI -->|"本机 HTTP 工具回调"| API
    API --> GW["ReviewTools<br/>工具分派与校验"]
    GW --> CODE["JavaParser / SymbolSolver<br/>片段检索"]
    GIT --> CODE
    GW --> RUN["VerificationRunner<br/>有界测试队列"]
    GIT -->|"Target 快照"| RUN
    RUN -->|"只读输入与受控 argv"| BOX["Docker Linux 容器<br/>离线 Maven / Surefire"]
    GW --> STORE["任务目录<br/>证据、Trace、报告"]
    WF --> STORE
    RUN --> STORE
```

### 模块职责

| 模块 | 负责的工作 |
| --- | --- |
| `ReviewController` / CLI | 提交与查询，输入校验，展示状态、报告与证据。 |
| `ReviewWorkflow` | 分配任务 ID，执行状态转换、调度、超时与发布报告。 |
| `GitReviewRepository` / `JavaCodeIndex` | JGit 提交树 diff、快照、Java 源码范围、声明、引用、已有测试索引。 |
| Node Runtime | 定义工具 schema、系统提示和百炼配置，复用 Pi 运行循环。用 `fetch` 调 Java 工具。子进程启动和超时由 Workflow 管理。 |
| `ReviewTools` | Java 工具白名单、参数与范围校验，分派到 Git、代码检索、测试和报告校验。 |
| `VerificationRunner` | 从候选测试生成固定命令，独立排队并执行，归类结果与清理容器。 |
| `ReviewFiles` / `ReportWriter` | 存任务状态、证据、验证记录和 Trace，发布 JSON 及 Markdown。 |

保持一层工具分派和直观 Java 类。建议仅在快照版本绑定、任务状态转换、容器清理、证据发布处补中文注释，说明约束及原因。

## 5. Agent 工具与循环契约

所有工具隐式绑定当前审查任务。模型只填业务字段。下表的 ID 均由 Java 产生。

| 工具 | 入参与结果 | 取舍 |
| --- | --- | --- |
| `getChangeSummary` | `cursor?`。返回分页变更文件、变更类型、Base/Target 行范围、小段 diff 和对应证据 ID。 | 保留作补查工具。第一页由 Java 随 `start` 提供，模型可以跳过调用。 |
| `inspectCode` | `side: BASE\|TARGET, path, startLine, lineCount?`。优先返回包含定位点的方法范围，超出上限时返回邻近行。给出实际范围、声明 `symbolId` 与 Evidence ID。 | 必须。提供跨版本及精确行号证据。 |
| `findReferences` | `symbolId, limit?`，MVP 接受 Target 的方法声明。返回调用位置、精度类别和覆盖范围。 | 保留。输出 `RESOLVED` 或 `CANDIDATE`，作为下一次读取的入口。 |
| `searchEvidence` | `scope: SOURCE\|TESTS, query, limit?`。在标准源码根内做字面匹配，排序后返回行定位或 `testId`。 | 保留。源码回退和查已有测试共用，省去独立的测试发现工具。 |
| `runVerification` | `testIds, hypothesis, evidenceIds`。只能使用已返回的候选 ID，附简短可检验假设与关联证据。回传 `verificationId`、结果、计数和受限摘要。 | 必须。允许模型决定是否运行以及选哪些测试，Java 决定执行方式。 |
| `submitReview` | 一次提交 `summary, findings[], coverageNote`。finding 包含标题、严重度、影响说明、变更证据 ID、代码证据 ID 与可选验证 ID。 | 用它替代逐条 `submitFinding`，统一处理空发现、校验引用和最终发布。 |

1. Java 解析两个 commit，生成差异摘要、覆盖提示和第一批 diff 证据。系统提示只定义审查目标、工具规则、引用与结束条件。摘要作为单独的数据消息传入。
2. Pi 发起模型请求。模型可通过工具逐次缩小范围，并用代码片段提出可检验的假设。工具结果回到 Pi 后自动进入后续请求。提示词要求说明现有测试能覆盖什么，允许缺少适合的测试时结束并记录理由。
3. 模型提交候选报告。Java 要求每个 finding 至少有当前任务真实的变更证据和源码证据，验证引用指向已结束的实际测试记录。基于结果记录计算验证状态。结构不合格或 ID 不存在时返回可读错误，允许在预算内修正。完全没有源码探索的模型提交不能将含 Java 变更的任务标为完成。
4. Java 接受合法提交后关闭该任务的工具入口。Pi 用 `finishTurn` 结束当轮，Node 正常退出，Java 发布报告。模型提前结束时可在预算内补提示一次。仍无有效提交则记 `FAILED`，保留已收集证据。没有 Java 变更时直接生成 `NO_JAVA_CHANGES`，列出检测到的 POM 或配置变化及审查范围。 [Pi Agent Loop 源码](https://github.com/earendil-works/pi/blob/v1.5.1/packages/agent/src/agent-loop.ts)

报告区分 `STATIC_ONLY`、`TEST_PASSED`、`TEST_FAILURE_OBSERVED`、`VERIFICATION_INCONCLUSIVE`。选中测试失败支持报告描述观察到的现象，单独运行 Target 无法把失败归因给该提交。通过只代表运行的测试范围。Java 校验引用和结果事实，模型对代码语义的判断仍需人工复核。

## 6. 一次完整审查任务

假设 Target 将折扣门槛从 `amount >= minSpend` 改成 `amount > minSpend`。已有 `DiscountPolicyTest` 覆盖刚好等于门槛的订单。以下工具顺序是模型可能产生的一次轨迹。

```mermaid
sequenceDiagram
    actor U as CLI
    participant J as Java Workflow
    participant P as Pi Runtime
    participant Q as Qwen
    participant T as Java HTTP 工具入口
    participant D as Docker Runner
    U->>J: submit(repo, base, target)
    J-->>U: 202 reviewId, CREATED
    J->>J: ANALYZING，读取提交树与 diff
    J->>P: 启动子进程，stdin 传门槛 diff 与证据 ID
    P->>Q: prompt 与工具 schema
    Q-->>P: inspectCode
    P->>T: POST inspectCode
    T-->>P: 片段、E02、symbolId
    P->>Q: toolResult E02
    Q-->>P: findReferences
    P->>T: POST findReferences
    T-->>P: CheckoutService 及调用位置
    P->>Q: 回传调用方
    Q-->>P: searchEvidence，查门槛测试
    P->>T: POST searchEvidence
    T-->>P: DiscountPolicyTest 与 testId
    P->>Q: 回传测试候选
    Q-->>P: runVerification，检验等于门槛
    P->>T: POST runVerification，传 testId 和证据
    T->>J: VERIFYING
    T->>D: 异步提交 Target 测试
    U->>J: status(reviewId)
    J-->>U: VERIFYING
    D-->>T: 选中测试断言失败，V01
    T->>J: ANALYZING
    T-->>P: V01 与失败摘要
    P->>Q: 回传实际结果
    Q-->>P: submitReview 引用 E01、E02 与 V01
    P->>T: POST submitReview
    T-->>P: 接受候选报告
    P-->>J: 进程正常退出
    J->>J: 保存报告，发布 COMPLETED
    U->>J: report(reviewId)
    J-->>U: 风险、代码行号和测试失败范围
```

Java 始终按固定状态与约束运行，模型可改变查证顺序或测试选择。若另一个变更在调用方已能解释，Agent 可选择只查看有限证据并提交静态结论。

## 7. Context、Evidence Store 与 Session

| 概念 | 内容 | 生命周期与责任方 |
| --- | --- | --- |
| Context | 实际送入当次模型请求的系统提示、工具 schema、初始 diff 摘要和已有轮次消息。 | Node 每次请求控制边界，Java 提供结构化代码与测试片段。 |
| Evidence Store | 可回溯的代码片段，含提交、相对路径、实际行范围及 Git blob ID。 | Java 先持久化再回传 ID，可在进程退出后查询。 |
| Session | Pi 的当前对话和工具运行状态，包括 tool call 与 result 的配对。 | Node 每个任务一份内存状态，随进程释放。JSONL 审计只保留重建执行轨迹所需字段。 |

### 7.1 Diff 定位、引用与裁剪

- 用 JGit `RevWalk` 解出提交与树，`DiffFormatter` 扫描两树并提取 edit ranges。比较语义是指定 Base 到 Target 的树差异，不自动换成 merge-base。保留 ADD/MODIFY/DELETE，首版可把 rename 表示为删加。内部 Git 范围是零基半开区间，外部证据用各版本独立的 1 基闭区间。插入或删除的一侧可以无行范围。片段由相应提交树的 blob 读取，工作区未提交内容不参与。
- 用 JavaParser 按 Java 17 解析并找包含 diff 行或查询行的声明。Target 快照的 `src/main/java` 与 `src/test/java` 可作为两个 `JavaParserTypeSolver` 根，通过 `CombinedTypeSolver` 配合受限 `ReflectionTypeSolver` 解 JDK 类型。通过遍历 `MethodCallExpr`、调用 `resolve()` 并匹配声明签名，反查当前扫描范围内的调用点。对未解析节点按方法名和参数个数回退，显示为候选。若声明已在 Target 删除，先读 Base 声明，再在 Target 用 `searchEvidence` 找残存使用点。提供扫描范围、未解析数和截断标记。Lombok、生成代码、外部依赖、反射、动态分派的实际目标以及 Spring 运行时注入都可能超出范围。MVP 无需在宿主机运行 Maven 来补齐 classpath。 [JavaParser 项目与符号解析说明](https://github.com/javaparser/javaparser/tree/javaparser-parent-3.28.2) · [SymbolSolver 实现](https://github.com/javaparser/javaparser/tree/javaparser-parent-3.28.2/javaparser-symbol-solver-core)
- 裁剪优先保留 diff 附近和完整小方法，超出时按实际行范围返回片段并标注 `truncated`。初始上下文使用 M2 的 diff 首页，源码工具结果上限 4 KiB、验证摘要上限 16 KiB、单片段 60 行。Node 默认最多 16 次模型请求、24 次工具尝试，配置上限为 32 / 64，单次模型输出上限 2,048 tokens。Java 每任务最多运行三组不同测试，每组最多三个类。启动 JSON 上限 128 KiB，退出后读取的 Node Trace 上限 2 MiB；这些值与 M4 / M5 实现同步。
- Pi 原生维护消息和工具往返。CodeGuard 的最小实现是按提交检索、用 AST 定位范围、限制返回内容、保存已展示证据。会话全程保存在内存中，达到预算就结束。

证据建议字段为 `evidenceId, kind, side, commitSha, path, blobId, startLine, endLine, snippet`。差异证据保留两侧范围，删除可引用 Base。Java 保存证据后才返回任务内 ID。报告显示 `commitShort:path:Lx-Ly` 和 ID，查询可取回当时展示的片段与完整 SHA。普通检索命中只提供定位，需要具体源码才能支持 finding。

## 8. Harness 与 Docker 执行

| 层 | 责任 |
| --- | --- |
| Pi SDK | 工具 schema 参数解析、串行工具执行、生命周期事件、取消信号、模型与工具结果消息编排。 |
| CodeGuard | Node 限制轮次和工具次数。Java 统一校验工具白名单、文件范围和 testId，记录 Trace、管理超时和清理。 |
| OS / Docker | 隔离文件系统、网络和进程，限制容器资源。 |

### 8.1 输入与密钥边界

- JGit 只打开操作者登记的本地常规仓库，直接读取提交树。工具只接受提交内的相对路径，拒绝绝对路径和上级跳转。快照由 Java 导出普通 blob 到任务临时目录，统一检查落点和大小，遇所需符号链接、子模块或不可安全落盘的路径时停止验证。
- 代码、注释、POM 和测试输出作为数据处理。Pi 只注册审查工具。Java 回调入口统一做任务与参数校验，记录工具、状态、耗时和结果 ID。路径越界和未登记测试在启动容器前拒绝。
- 本机服务绑定 `127.0.0.1`，CLI 与 Node 使用同一个本地访问 token。百炼 Key 由环境注入模型 Runtime，和本地 token 分开，两者都不传入容器或写入 Trace。模型地址、镜像和挂载来自可信配置。首版只审查操作者明确允许发送代码片段的仓库。

### 8.2 离线执行与结果判定

1. 使用固定的 Maven/JDK 17 Linux 镜像。用可信样例 POM 预置依赖及 Surefire provider，并实测离线运行。目标 POM、插件和测试都在容器里执行。 [Maven 镜像](https://github.com/carlossg/docker-maven) · [Maven CLI](https://maven.apache.org/ref/3.9.11/maven-embedder/cli.html)
2. 每组测试使用独立容器。只读挂载 Target 快照，将 `pom.xml`、`src` 和镜像内依赖复制到有大小上限的临时工作区。容器用非 root、只读根文件系统、`--network none`，限制 CPU、内存、PID 和输出。仅挂载任务快照，隔离宿主用户目录、`.m2`、Docker socket 和凭证。建议默认 2 CPU、2 GiB RAM、128 PID、120 秒。 [Docker 容器选项](https://docs.docker.com/reference/cli/docker/container/run/) · [Windows WSL 2 后端](https://docs.docker.com/desktop/features/wsl/)
3. Java 将已登记的 `testId` 映射到全限定类名，通过固定 argv 执行 `mvn -B -o -N -Dtest=example.DiscountPolicyTest test`。镜像配置临时本地依赖目录。仓库 wrapper、`.mvn`、用户指定命令与 Maven 参数均不进入执行路径。 [Surefire 定向运行](https://maven.apache.org/surefire/maven-surefire-plugin/examples/single-test.html)
4. 保留退出码、选中类、能识别的 Surefire 控制台计数和有上限的日志摘要。只有所选类均实际运行、存在未跳过的测试且成功退出时才记 `PASSED`。非零退出且有选中测试失败证据为 `TEST_FAILED`。到时限为 `TIMEOUT`。零执行、部分执行、构建或依赖失败、摘要无法确认均归 `INCONCLUSIVE`，附观察到的原因。M3 用固定镜像和夹具验证摘要格式。日志是运行观察，适用于项目的受控回归样例。
5. 创建前在验证记录中保存容器名，按 `create --pull=never → start -a → rm -f -v` 执行。退出、异常和超时共用一处清理逻辑，超时主动删除容器。重启时按中断记录中的容器名做一次清理尝试，失败写入日志。

## 9. Workflow 与任务状态

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> ANALYZING: 审查 worker 领到任务
    ANALYZING --> VERIFYING: 接受新验证请求
    VERIFYING --> ANALYZING: 验证产生终态结果
    ANALYZING --> COMPLETED: 报告已发布
    CREATED --> FAILED: 重启恢复或调度异常
    ANALYZING --> FAILED: 整体超时或审查失败
    VERIFYING --> FAILED: 整体超时或任务中断
```

- 审查与测试各用一个 worker，等待队列默认分别为 2 / 1（可配置，最大各 16）。任务落盘并入队后返回 202 和 ID。队列满返回 429，已落盘却未能入队的记录标为 `FAILED`。Java 审查 worker 等 Node 退出，测试在独立执行器运行，CLI 可继续查询。
- 新测试进入 `VERIFYING`，返回结果后回 `ANALYZING`，Pi 在原工具请求里获得结果并继续。单次测试超时作为工具结果。整体截止从 `ANALYZING` 开始，默认 240 秒、配置上限 600 秒，不计排队时间。测试执行最多 120 秒；验证 HTTP 等待最多 200 秒以覆盖检查、创建、执行和清理，并受任务剩余时间约束。模型请求最多 45 秒，短工具 HTTP 最多 4 秒。整体超时停止 Node、取消测试等待并由 Runner 清理容器，任务记 `FAILED`。终态后忽略晚到结果。
- `POST /reviews` 接收 `repoPath, baseSha, targetSha, requestId`。同请求 ID 与同输入返回原任务，输入冲突返回 409。主动重跑使用新 ID。任务内对同一组排序去重后的 `testIds` 复用已有结果。查询沿用 `GET /reviews/{id}`、`GET /reviews/{id}/report` 和 `GET /reviews/{id}/evidence/{evidenceId}`。
- 单实例启动读取已有任务，把未结束的 `CREATED / ANALYZING / VERIFYING` 标为 `FAILED`，原因记 `INTERRUPTED`。保留证据与 Trace，正式报告只在 `COMPLETED` 时可读。重跑从提交重新分析。

## 10. 数据存储与报告

| 任务目录文件 | 内容与写入规则 |
| --- | --- |
| `job.json` | 输入、请求 ID、状态、起止时间、错误码、报告路径。单任务串行状态更新，临时文件同目录写完后原子替换。 |
| `evidence/E0001.json` | 不可变证据。保存成功后才给模型返回 ID。 |
| `verifications/V0001.json` | 测试键、Target SHA、容器名、选中与观察到执行的测试、耗时、退出码、结果和摘要。 |
| `trace.jsonl` | Java 按工具追加 `ts, callId, tool, elapsedMs, outcome, evidenceIds, verificationId`。Node 从 Pi 事件汇总请求数和 usage，退出时写入一份统计 JSON，Java 读回后追加到 Trace。 |
| `report.json` 与 `report.md` | 结构化主报告及人类可读渲染。包括输入 SHA、范围、发现、引用、测试结果、限制和诊断。两个报告文件完成后再发布 `COMPLETED`，以 `job.json` 作为可见性标记。 |

临时快照和日志尾部按各自上限管理，任务结束清理工作快照，保留报告所引证的文本片段。测试容器无权写这些文件。当前查询主要由任务 ID 直达，幂等键在启动时由任务文件重建到内存，PostgreSQL 的查询和事务能力在这个规模下收益有限。

## 11. Agent Evaluation

### 11.1 样本与基线

用自建 Git 夹具为主，后续可补带来源的公开小型仓库案例。采用可移植的 Git bundle 保存夹具提交，导入后验证 SHA。每个 `cases/<id>/case.json` 记录 fixture、Base/Target SHA、真实风险类型、预期路径及行范围、可验证测试和预期观察。判分标签独立于 Agent 可见的 diff 与源码。MVP 建议做 6 个样本。

| 样本 | 预期事实 |
| --- | --- |
| 金额阈值边界回归 | Base 通过，Target 的等值测试失败。 |
| 可空输入分支删除 | 相关调用方可传空值，Target 已有测试暴露失败。 |
| 跨类默认值变化 | 查调用方可形成静态风险，仓库缺直接覆盖测试。 |
| 方法安全重命名 | 调用点同步修改，相关测试通过，无缺陷标签。 |
| 等价条件重构 | 边界语义保持，相关测试通过，无缺陷标签。 |
| 仅测试重排 | 生产行为不变，无缺陷标签。 |

构造缺陷时用小而可审查的真实提交。对有已知失败的夹具，用人工选定测试在两侧各验证一次，记录预期结果。此步骤为评测建立事实标签，与 Agent 在线只跑 Target 的 MVP 边界相容。另用独立安全夹具验证超时、越界、联网和零测试。

- **直接 LLM 基线**使用同一 Qwen 模型 ID、同一截取后的初始 diff 和同样的审查问题，单次请求、无业务工具。两组共用风险描述和提交位置字段。基线可给出测试建议，Agent 额外提供 Evidence ID 与实际验证记录。M6 实际使用 `qwen3.6-plus` 服务别名，尚不能保证不可变日期快照；初始输入复用 Java 保存的有界 diff 首页，不等于完整仓库 diff。
- **完整 Agent**使用同一个初始输入与模型，在明确的总预算内追加工具证据和真实测试结果。评测分别报告效果和资源开销，说明多轮方案消耗更多模型请求和可用信息。配置记录模型 ID、采样配置、prompt 版本、Runner 镜像摘要与预算。默认每案例每模式跑一次，小样本波动可做 3 次重复并列出原始结果。

### 11.2 指标与记录

M6 已实现 `eval/` 入口、独立标签、真实两组运行与三案 Context 对照。`CODEGUARD_CONTEXT_MODE=AST|FULL_FILE` 只改变 inspectCode 的候选文件范围；默认仍是方法/行窗口、60 行与 1,600 内容字节，评测完整文件模式限制为 350 行与 12,000 内容字节（工具整体 16 KiB）。两组保持 16 请求、24 工具、240 秒预算。真实模型本轮都从第 1 行请求，因此实验验证的是窗口/字节裁剪，不是 AST 定位收益；结果与局限见 [评测报告](./CodeGuard-Agent评测报告.md)。

- 缺陷样本检出率按发现与人工标签的风险机制和位置匹配计算，以所有计划运行的缺陷样本为分母，失败运行无检出。正常样本误报按至少一个不成立 finding 的案例计数，同时列完成率，便于解释失败运行。保留逐案例判定、分子和分母。
- 引用有效率在两组共用的提交路径和行范围上评估，人工检查是否支持陈述。Agent 另统计 Evidence ID 可解析率、测试报告引用正确率和适用案例的相关测试实际执行率。
- 记录成功交付数、失败数、总耗时和测试耗时。Node 汇总 Pi `message_end` 中的模型请求数和输入、输出 token，缺失单列。Java 从工具 Trace 和验证记录统计调用次数与容器执行次数。
- 用有缺陷样本和正常样本展示不同工具选择，展示从某条 finding 回溯到提交片段与测试结果。脚本输出 JSON 与人读表格，保留失败案例，评估结果以实际运行数字为准。

## 12. MVP 清单与里程碑

| 里程碑 | 模块与依赖 | 可运行成果与验收 |
| --- | --- | --- |
| M1 真实工具往返 | Pi、Qwen、最小 Spring Boot 工具入口 | Pi 调用 Java 合成工具，Qwen 下一轮使用 Java 返回的值。 |
| M2 提交与取证 | JGit、JavaParser、Evidence Store，复用 M1 入口 | Pi 读取真实 diff 和代码片段。Java 给出范围、引用候选与测试 ID，脏工作区不影响取证。 |
| M3 离线验证 | Docker、Maven、Runner，依赖 M2 快照和 testId | 离线运行选中测试，验证通过、失败、无法确认与超时，清理容器。 |
| M4 完整审查 | 子进程生命周期、六个工具与报告，依赖 M1–M3 | 一次前台审查产出报告与 Trace。至少两个案例展示不同取证路径。 |
| M5 异步交付 | 本机任务 API、状态、文件持久化，依赖 M4 | 提交后可查状态和报告，验证基本去重、超时与重启中断。 |
| M6 轻量评测 | 样本、判分与统计，依赖 M5 | 同一案例集运行直接 LLM 和完整 Agent，对照逐案例证据、测试和用量。 |

M5 交付审查 MVP 的全部运行能力，M6 交付评测与展示。功能验收依次检查输入、Java 差异、按需检索、风险判断、定向测试、结构化报告、工具 Trace。开发任务与验收细目见 [CodeGuard 开发任务清单](./CodeGuard-开发任务清单.md)。

## 13. 五个技术亮点的实现与验收

| 亮点 | 机制及核心模块 | 难度 | 最小可交付与验收 |
| --- | --- | --- | --- |
| Agent 自主代码审查 | Pi Agent Core 循环，`ReviewTools` 给出片段、引用与测试，`submitReview` 统一提交。 | 中 | 在边界回归上自主查证并选中相关测试，在正常改动上给出合理结论。Trace 展示决策顺序不同，报告能拒绝伪造 ID。 |
| Context Engineering | Git 定位、AST 范围选择、片段裁剪与 Evidence ID，Pi 管会话消息。 | 中 | 只发送有上限的片段，能回溯 Base/Target 原文与行号。对超大片段可解释截断。 |
| Agent Harness | Pi schema 和预算，Java 工具白名单与参数校验，Docker 执行隔离。 | 中 | 路径越界和未登记测试被拒绝，容器无法读取宿主哨兵或外联，超时能清理容器。 |
| Workflow 与异步任务 | Java 状态转换、两类有界执行器、文件持久化与本机 HTTP。 | 中 | 测试执行时 CLI 能查询 `VERIFYING`，结束回到 `ANALYZING`。重启后记录中断，重复提交和重复验证不多跑。 |
| Agent Evaluation | 可复用 Git 夹具、同模型对照、结构化判分、Trace 与用量统计。 | 中 | 六个有明确预期的案例可重复运行，输出逐案结果、原始计数、耗时和 token，呈现漏报或误报。 |

## 14. 技术风险与 M1 启动条件

| 风险 | 首版处理与判断门槛 |
| --- | --- |
| Pi 版本迭代和百炼地域差异 | 锁定包并对照相同 Git tag 的类型。M1 以真实模型消费 Java 回调结果作为接入验收。 |
| 离线 Maven 在样例外缺依赖 | 固定镜像和受控样例，以实际离线 `test` 验证插件闭包。扩展第三方仓库支持时按新依赖集另验收。 |
| 静态解析有缺口 | 以已解析声明签名与候选标记区分精度。对动态调用或 Lombok 明示覆盖限制。 |
| 测试在 Target 失败却已有历史原因 | 报告记录观察结果、选中测试和目标 SHA。评测用已知 Base 结果，产品化成对运行留后续。 |
| Docker 权限与 Windows 路径 | M3 用当前 Windows 环境验证只读 bind、大小写、资源限制和清理。遇文件共享问题优先把 Runner 相关进程和数据放在同一 WSL 环境重验。 |
| 模型提前结束或选错测试 | 校验报告结构与证据，限一次修正，Trace 保留失败。采用有清晰边界和负例的真实案例评测。 |

方案与任务拆分已具备进入 M1 的条件。M1 开工时准备 Java 17、Maven、Node.js 24、可访问的百炼端点及对应 Key。用一个合成 Java 工具完成首个真实往返，Git 取证和 Docker 环境分别在 M2、M3 接入。
