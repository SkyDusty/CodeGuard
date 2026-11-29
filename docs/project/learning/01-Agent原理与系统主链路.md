# 01｜Agent 原理与系统主链路

本章回答一个问题：**一次模型建议，怎样经过工具执行、证据与测试，成为用户能查询的正式审查结果？**

适合已有 Java/Spring 基础、尚不熟悉 Agent 工程的读者。先读每部分的解释，再看代码；标题的学习等级适用于该小节。代码均摘自当前工程，省略处会注明，不是完整函数。本文不修改代码，也没有重新运行模型。

**版本约定（2026-11-22更新）：** 实现讲解以 P1 修复及 CR 强化后的源码为准；贯穿的 C01 仍是 M6 留存的历史运行。其原报告没有后来的 codeCoverage/agentAnalysis/rationale 结构，不能当作新策略重跑。当前服务默认 contract-v1，调查策略和四字段风险依据见 [07 专题](C:/Users/skydusty/work/xm/docs/learning/07-跨文件契约审查策略与真实案例.md)；整套教材见 [学习入口](C:/Users/skydusty/work/xm/docs/learning/README-学习入口.md)。

---

## 第一部分：先理解 Agent，再理解 Pi

### 1.1 我们缺少的不是一句代码评价【必须掌握】

看到 `>= 100` 变成 `> 100`，普通 LLM 可以解释边界变化。但如果想知道现有测试是否明确要求包含 100，就需要获取 Prompt 外的信息；如果想知道测试现在是否失败，还需要真正执行程序。

因此工程问题变成了：给模型提供哪些行动、谁执行行动、结果怎样回到下一次判断、什么时候允许结束。Agent 系统的价值在这个闭环，而不只是让回答变长。

### 1.2 四个概念各管一层【必须掌握】

| 概念 | 先用一句话理解 | CodeGuard 中的对应 |
|---|---|---|
| LLM | 根据当前输入生成下一次输出的模型 | 百炼 Qwen |
| Tool Calling | 模型以约定结构提出“调用某工具及参数” | 请求 inspectCode、runVerification 等；本身不执行 Java |
| Agent | 围绕目标反复获取模型输出、执行工具、回传结果的运行过程 | Pi Agent + 本项目的工具、提示、预算和提交规则 |
| Workflow | 程序管理的确定性生命周期 | Java 任务入队、状态转换、发布、失败与中断 |

一次 Tool Calling 可以只是普通应用中的一个步骤；不自动意味着已经构建了完整 Agent。反过来，Agent 也不是一个拥有无限权限的“人”：它能行动，是因为程序暴露了具体的受控能力。

Workflow 与 Agent 可以共存。Workflow 知道“这个任务正在分析还是验证”，但不会因此知道“下一步应该先查 Base 还是先找测试”。后者在本项目由模型结合工具结果选择。

### 1.3 Agent Loop 到底循环什么？【必须掌握】

把一轮拆开看：

1. Runtime 给模型发送问题、工具说明和当前消息上下文。
2. 模型返回普通文本，或一个/多个结构化工具调用。
3. 有工具调用时，Runtime 按名称找到执行回调，验证参数并执行。
4. 执行结果作为工具返回消息加入上下文，保留与原调用的关联。
5. 再请求模型。模型能根据新证据继续调查，而非只重复初始猜测。

这里真正反复发生的是**模型请求与行动结果之间的反馈**。不要求每次请求都调用一个工具，也不要求固定顺序。C01 中每轮恰好调用一次，是一次运行结果，不是 Agent 的定义。

```mermaid
flowchart TD
    C["当前问题 + 工具定义 + 消息历史"] --> M["请求 Qwen"]
    M --> T{"提出工具调用？"}
    T -->|是| G["SDK 检查与回调\nJava 校验并执行"]
    G --> R["结果关联原调用\n加入消息上下文"]
    R --> E{"合法提交已接受\n或触发终止条件？"}
    E -->|否| C
    E -->|是| X["结束 Agent，交给 Java 判定任务结果"]
    T -->|否| N["模型本轮结束"]
    N --> P{"CodeGuard 已有合法提交？"}
    P -->|是| X
    P -->|否| F{"仍有预算且尚未补提示？"}
    F -->|是：补一条用户消息| C
    F -->|否：无合法提交| X
```

这张图是原理图，不是我们重新实现的一段循环。SDK 有自己的循环和消息结构；CodeGuard 通过钩子施加结束条件。模型自然停止不等于任务成功：本项目要求合法 submitReview。没有提交且没有其他终止原因时，Runtime 最多再补一次提醒；最后仍无合法提交，就保存失败而非伪造报告。

### 1.4 工具结果为什么必须带回原调用？【必须掌握】

模型提出的行动包含工具名称、参数和调用标识。返回结果必须与该行动对应，否则同轮出现两个 inspectCode 时，就无法可靠区分哪份结果回答哪次请求。

Pi 为工具 execute 回调提供 callId；项目将它传到 Java，用于 HTTP 请求审计。HTTP 负责这一来一回的响应匹配；Pi 负责把回调返回值接成模型上下文中的工具结果。到了百炼兼容接口，会按工具消息及相应调用标识表达。业务代码不手工拼接下一轮完整 Chat 消息。

**了解即可：** SSE 如何分块、工具参数如何逐步组装，以及 Pi 内部 `toolResult` 到提供方消息角色的转换。先理解关联关系，不必背底层事件协议。

### 1.5 Pi 提供什么，我们实现什么？【必须掌握】

本项目锁定 `@earendil-works/pi-agent-core` 与 `@earendil-works/pi-ai` 1.5.1，不是直接使用带默认读写文件/Shell 工具的通用 Coding Agent。

| SDK 负责 | CodeGuard 自行实现 |
|---|---|
| Agent 内存状态、消息积累、模型/工具循环 | 系统提示、六个业务工具和调查目标 |
| 工具调用的协议处理、schema 检查、结果回传 | Node execute 到 Java HTTP 的适配、Java 参数及任务校验 |
| 原生 beforeToolCall / finishTurn、事件与取消入口 | 在这些入口上检查预算、接受提交后终止、记录 Trace |
| Pi AI 的提供方接入、流式模型调用与 usage | 百炼模型配置、环境凭证、非思考请求选项及成本统计 |

Pi 不知道 Git Commit、testId 和 Evidence ID 的业务含义，更不会替我们验证这些 ID 是否属于当前任务。Java 的校验也不能替代 SDK 的消息循环：它们解决的是不同问题。

---

## 第二部分：沿一次 C01 审查追踪数据

本部分先讲运行过程。具体 Trace 数值在第五部分核对，暂时不研究每个异常分支。

### 2.1 请求进入 Spring，而不是直接进入模型【必须掌握】

用户调用 `POST /reviews`，请求包含 repoPath、baseSha、targetSha、requestId。入口是 [ReviewJobController.submit](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewJobController.java)：先校验本机 token，再交给 [ReviewWorkflow.submit](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewWorkflow.java)。

Workflow 检查输入和 requestId。同一个 requestId、同输入返回原任务；输入冲突拒绝。新任务保存 job.json、登记 reviewId 并进入有界审查队列，通常立即返回 HTTP 202。**202 只表示已接受，不表示审查已成功。** worker 可能很快开始，因此初次响应/查询未必能捕捉 CREATED。

后台 `ReviewWorkflow.run` 把状态推进 ANALYZING，读取两个提交，建立 M2Review 和 ReviewSession。GitReview 读取提交树并导出 Target 快照，不使用当前工作区的 Java 文件冒充提交内容。

### 2.2 Java 准备起点，再启动 Node【必须掌握】

`AgentProcess.run` 调用 `session.initialSummary()`，生成 Diff 首页及初始证据。C01 首页是 DiscountPolicy 第 4 行的前后对照：Base `>= 100`，Target `> 100`；还有 nextCursor 可以补查其他 hunk。

Java 把 reviewId、port、提交、initialSummary、deadlineEpochMs、模型与工具预算等作为一份 JSON 写给子进程。Node 运行的是 `agent-runtime/dist/full-review-main.js`，即 TypeScript 编译产物。它不是 Spring 容器中的 Bean，也不能直接调用 Java 对象的方法。

没有可审查 Java 变更时，Java 可直接发布 NO_JAVA_CHANGES，跳过 Node；后续主线讨论的是 C01 这种需要 Agent 的任务。

### 2.3 Pi 获得工具，Qwen 才能提出行动【必须掌握】

Node 校验启动数据，配置 Qwen，创建 Pi Agent。模型看到系统提示、工具 schema 与初始摘要。它没有获得整个仓库，也不会自动看到磁盘上所有已保存证据。

C01 第一次请求选择 inspectCode，参数为 TARGET、DiscountPolicy 路径、startLine=1、lineCount=20。Pi 找到对应 execute，Node 经 HTTP 回调 Java，得到该文件实际的 1–6 行。Pi 把结果加入上下文并发起下一次模型请求，Qwen 随后要求读 Base。

“为什么模型先读 Target”只能从可见行动讨论；日志没有记录完整内部思维，不能替模型编造一段推理独白。

### 2.4 从源码差异到测试假设【必须掌握】

C01 接着搜索 TESTS 中的 `DiscountPolicy`，Java 返回 `example.DiscountPolicyTest`。模型又读取该测试，看到 includesThreshold 对 100 的断言，然后提交 runVerification：testIds、hypothesis 和 evidenceIds。

模型自主选择了测试。Java 则检查：这个测试 ID 是否已通过本任务 TESTS 工具返回、证据是否可引用、Target 是否一致、预算是否允许。通过后，把实际执行交给独立测试 worker 和原 VerificationRunner。

测试在断网、非 root、只读输入的 Docker 中，按固定 Maven 参数离线运行。Agent 不能传入自由 Shell 命令。Workflow 进入 VERIFYING，HTTP 回调限时等待结果；测试结束后回 ANALYZING，Pi 继续获得同一次工具调用的结果。

### 2.5 结果是观察，不是自动归因证明【必须掌握】

Runner 根据 Surefire XML、实际选中类、计数和退出码给出 TEST_FAILED：选中的 1 项测试执行，1 项断言失败。Qwen 得到结果后提交风险描述及关联 ID。

测试通过或失败都是**所选 Target 测试的观察**。没有在线运行 Base 时，不能把这次失败单独表述成“双版本测试证明新提交引入”。静态前后代码对照和测试观察可以共同支持分析，但要分别说明来源。

### 2.6 提交、发布、完成是三个时间点【必须掌握】

submitReview 被 Java 接受后只形成候选；Node 用 Pi 原生机制结束循环。Java 还要确认子进程正常退出、成功统计存在、候选合法且未超时，才发布 report.md/report.json。随后 Workflow 持久化 COMPLETED，报告查询接口才放行。

所以 C01 的 TEST_FAILED 与任务 COMPLETED 并不矛盾：前者说业务测试失败，后者说审查流程成功交付了真实观察。

### 2.7 先认清五种标识【建议理解】

| 标识 | 连接哪些对象 | 不要误认为 |
|---|---|---|
| reviewId | 一次任务及其 Session、子进程、目录和报告 | Git 版本 |
| callId | 一次模型工具调用、HTTP 请求和执行日志 | 持久化代码证据 |
| evidenceId | 一个提交侧的路径、行范围和代码片段 | 模型结论已经正确 |
| testId | 已发现测试类，如 example.DiscountPolicyTest | 可执行的 Shell 命令 |
| verificationId | 一组实际验证记录及 Target、计数、结果 | 任务生命周期状态 |

Commit SHA 另行固定版本。symbolId 用来标识可供引用查询的 Target 方法，下一阶段再细读其生成规则。

---

## 第三部分：用八个文件理解核心机制

每节只取直接支撑主链路的代码。阅读顺序按依赖组织，不要求一次记住全部细节。

### 3.1 AgentProcess.java：跨进程的起点与完成门槛【必须掌握】

位置：[backend/src/main/java/io/codeguard/AgentProcess.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/AgentProcess.java)，`AgentProcess.run`。上游是 ReviewWorkflow.run，下游是 Node 启动入口。

```java
var builder = new ProcessBuilder(node, runtimeScript, "--codeguard-review=" + session.id());
builder.directory(script.toAbsolutePath().getParent().toFile());
builder.environment().put("CODEGUARD_LOCAL_TOKEN", token);
builder.redirectOutput(trace.toFile());
builder.redirectError(session.directory().resolve("agent-stderr.log").toFile());
child = builder.start();
```

这段不是调用 TypeScript 函数，而是启动独立进程。stdout 写 Agent Trace，stderr 写诊断文件；后续工具结果不从 stdout 回传。随后把启动对象写入 stdin 并关闭流：

```java
try (var input = child.getOutputStream()) {
    input.write(json.writeValueAsBytes(startContext));
}
```

startContext 里有初始 Diff 与预算，**没有 API Key 和本机 token**。token 显式放入子进程环境；百炼 Key 由子进程继承的环境取得。两种凭证用途不同：一个访问本机 Java，一个访问模型服务。

同一个 run 方法还按剩余时限等待 Node。退出码 0 只是条件之一：没有合法候选、runtime_end 没有确认成功、或发布时已超时，均不能完成正式报告。

**验证来源：** [AgentProcessTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/AgentProcessTest.java) 覆盖“零退出但无提交”“候选存在但非零退出”“超时”和成功发布。它使用受控 Node 脚本，验证门槛，不证明真实模型理解了代码。

### 3.2 full-review-main.ts：启动数据不是类型声明本身【建议理解】

位置：[agent-runtime/src/full-review-main.ts](C:/Users/skydusty/work/xm/agent-runtime/src/full-review-main.ts)，`main`。上游是 Java stdin，下游是 runFullReview。

```typescript
let input = "";
for await (const chunk of process.stdin) {
  input += chunk;
  if (Buffer.byteLength(input) > 131_072) { throw new Error("START_CONTEXT_LIMIT"); }
}
const start = JSON.parse(input) as ReviewStart;
validateStart(start);
const result = await runFullReview(start);
process.exitCode = result.success ? 0 : 1;
```

Java 关闭 stdin 后，循环读完这一份 JSON。`as ReviewStart` 是 TypeScript 类型断言，不会在运行时验证字段；真正的运行检查是 validateStart。可以类比 Java 中“把反序列化结果映射成业务输入后，仍需检查约束”，但 TypeScript 类型在编译成 JavaScript 后并不会作为 Java Class 那样存在。

`await` 等 Promise 完成，并不为每次等待自动创建一个 Java 式工作线程。Node 能在等待网络时交还事件循环；Java 那边等待子进程/测试的 worker 仍会被占用，不能据此称全系统无阻塞。

### 3.3 qwen.ts：Pi AI 适配模型，业务不重写协议【建议理解】

位置：[agent-runtime/src/qwen.ts](C:/Users/skydusty/work/xm/agent-runtime/src/qwen.ts)，`createQwen`。上游 runFullReview 调用它，下游 streamFn 取得模型和 Models 客户端。

```typescript
const models = createModels();
models.setProvider(createProvider({
  id: model.provider,
  baseUrl: model.baseUrl,
  auth: { apiKey: envApiKeyAuth("DashScope", ["DASHSCOPE_API_KEY"]) },
  models: [model],
  api: openAICompletionsApi(),
}));
```

model 是本文件前面构造的配置，默认 ID 为 qwen3.6-plus，baseUrl 指向百炼 compatible-mode/v1。OpenAI 兼容表示协议形态兼容，不表示调用了 OpenAI 模型。模型 ID 是服务别名，没有因写进配置就变成不可变日期快照。

Pi AI 管请求适配与流式响应；CodeGuard 提供环境凭证、模型信息及兼容选项。在 full-review.ts 的 onPayload 中，还加入 enable_thinking=false。各个 compat 字段和 SSE 解析细节本章**了解即可**；必须知道项目没有自己解析一套 Tool Calling 协议。

### 3.4 review-tools.ts：工具说明与权限不是一回事【必须掌握】

位置：[agent-runtime/src/review-tools.ts](C:/Users/skydusty/work/xm/agent-runtime/src/review-tools.ts)，`codeTools`、`reviewTools`。下游 runFullReview 将定义包装为 AgentTool。

```typescript
{ name: "inspectCode", description: "读取指定提交和位置的真实源码，优先返回 AST 方法范围、evidenceId 及可用的 Target symbolId。",
  properties: { side: { type: "string", enum: ["BASE", "TARGET"] }, path: string,
    startLine: { type: "integer", minimum: 1 }, lineCount: { type: "integer", minimum: 1, maximum: 60 } },
  required: ["side", "path", "startLine"] },
```

description 帮助模型判断用途，parameters/schema 规定输入形状；二者不会凭空产生真实读取能力。执行能力来自后面的回调和 Java 工具。

| 工具 | 模型提出的行动 | Java 必须控制的事实 |
|---|---|---|
| getChangeSummary | 要补看哪页 Diff | 固定两提交、真实 hunk 与证据 |
| inspectCode | 看哪侧、哪个相对路径和位置 | 提交内源码、范围、裁剪与 Evidence |
| findReferences | 查哪个 Target symbolId | 已解析与候选的精度边界 |
| searchEvidence | 搜 SOURCE 或 TESTS | 标准源码根、已有测试候选 |
| runVerification | 选择 testId 并提出假设 | 已返回测试、固定执行方式和真实结果 |
| submitReview | 提交分析与引用 | ID/任务/提交校验、候选报告和来源事实 |

工具参数没有 repoPath、其他 reviewId 或任意 Shell 字段。模型可以提议相对路径，不代表它能越过提交边界访问宿主文件；最终约束仍在 Java。

### 3.5 full-review.ts：一次 prompt 可以产生多次请求【必须掌握】

位置：[agent-runtime/src/full-review.ts](C:/Users/skydusty/work/xm/agent-runtime/src/full-review.ts)，`runFullReview`。上游 main，下游 Pi Agent、Pi AI 与 HTTP 工具适配器。

工具定义先映射为 SDK 对象。当前 `strategy = reviewStrategy(start.strategy)`，对应提示与 schema 由服务端启动配置选定。以下保留定义到回调的关系，省略 timeout 的计算、try/catch 和 Trace：

```typescript
const tools: AgentTool[] = toolsForStrategy(strategy.version).map(({ name, description, properties, required }) => ({
  name, label: name, description,
  parameters: { type: "object", properties, required, additionalProperties: false },
  execute: async (callId, args, signal) => {
    // 省略：timeout 计算及错误处理
    const result = await callTool(name, callId, args, signal, timeout);
    if (name === "submitReview" && (result as { accepted?: boolean })?.accepted === true) { accepted = true; }
    // 省略：Trace
    return { content: [{ type: "text", text: JSON.stringify(result) }], details: undefined };
  },
}));
```

对 Java 开发者，可把它理解为“用一组定义构造带异步回调的工具对象”。map 不是在此时执行所有工具；Pi 等模型实际选择后才调用 execute。`content` 是交回 SDK 的工具结果形状，Pi 负责接入消息历史；不是直接把 HTTP 字节流当最终用户回复。

代码创建 `new Agent`，在 initialState 注入 model、tools、systemPrompt，并指定 `toolExecution: "sequential"`。随后：

```typescript
await agent.prompt(reviewQuestion + JSON.stringify(start.initialSummary));
```

这是一条用户消息的入口，**不等于一次模型请求**。真正每次请求进入 streamFn，它将当前上下文交给 `models.streamSimple`。SDK 在工具结果回来后继续请求模型，代码不手写下一轮 messages。

循环为什么会停？以下 finishTurn 是原生钩子配置：

```typescript
finishTurn: () => {
  if (accepted || reason) { return { action: "end" }; }
  if (requests >= start.maxModelRequests) { reason = "MODEL_BUDGET"; return { action: "end" }; }
  return undefined;
},
```

accepted 来自 Java 接受 submitReview 的返回值；reason 可以来自超时、拒绝或预算。beforeToolCall 还会在提交后阻止同批后续调用，Java Session 也会拒绝晚到调用。不是只在 Prompt 里写一句“请停止”来保证结束。

请求计数放在 streamFn，工具尝试计数来自 tool_execution_start。即使未知工具或 schema 错误，也应计入尝试；统计里的尝试次数与允许真正执行的次数可能不同。超时通过信号/定时器取消，业务错误可由 SDK 作为错误工具结果交回，400 校验错误可在剩余预算内修正。

**验证来源：** [full-review.test.mjs](C:/Users/skydusty/work/xm/agent-runtime/test/full-review.test.mjs) 用受控模型检查合法提交后停止、非法提交修正、提前结束、预算及超时。C01 历史 Trace 则证明真实 Qwen 确实走过多轮，不将两者混为一类证据。

### 3.6 java-tool.ts：把执行回调接到 Java【建议理解】

位置：[agent-runtime/src/java-tool.ts](C:/Users/skydusty/work/xm/agent-runtime/src/java-tool.ts)，`requestReviewTool`。上游 callTool 的默认实现绑定了当前 start.reviewId，模型参数不能覆盖它；下游是 Spring 内部接口。

```typescript
response = await fetch(endpoint, {
  method: "POST",
  redirect: "error",
  headers: {
    Authorization: `Bearer ${localToken}`,
    "Content-Type": "application/json",
  },
  body: JSON.stringify({ callId, args }),
  signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
});
```

endpoint 在同函数中固定为 `http://127.0.0.1:<port>/internal/reviews/<reviewId>/tools/<tool>`，ID 与工具名经过 URL 编码。请求只发送本机 token，禁止重定向；百炼 Key 不会随这个请求发送给工具服务。

超时/不可用与 Java 的非 2xx 拒绝会成为不同错误。短工具与验证工具的等待预算不同，因为验证包含 Docker 生命周期，但都受整体剩余时间约束。这里不引入工具回执队列或另一套 IPC；HTTP 已提供请求/响应配对。

### 3.7 ReviewToolsController.java：回到当前任务的 Session【建议理解】

位置：[backend/src/main/java/io/codeguard/ReviewToolsController.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewToolsController.java)，`execute`、`executeAgent`。入口映射为 `POST /internal/reviews/{id}/tools/{name}`。

```java
if (!("Bearer " + localToken).equals(authorization)) {
    return error(401, "INVALID_TOKEN");
}
if (workflow.hasJob(reviewId) || (m4.active != null && m4.active.id().equals(reviewId))) {
    return executeAgent(reviewId, tool, request);
}
```

```java
Object result = workflow.hasJob(reviewId) ? workflow.execute(reviewId, request.callId(), tool, request.args())
        : m4.active.execute(request.callId(), tool, request.args());
return ResponseEntity.ok(result);
```

当前异步任务走 workflow.execute：先检查任务仍在可运行状态，再找到活动 Session，调用 session.execute。保留的 m1-demo、M2 独立探针和 M4 前台入口有其他分支，不需要本章逐个深挖。

Controller 不判断 Java 业务风险，只做访问、路由和错误映射；也不重新请求 Qwen。这样 Node 的一次工具请求最终确实落在 Java 执行，而非本地用假数据回复模型。

### 3.8 ReviewSession.java：行动可以自主，事实不能随意声明【必须掌握】

位置：[backend/src/main/java/io/codeguard/ReviewSession.java](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewSession.java)，`execute`、`verify`、`submit`、`publish`。上游是内部工具回调，下游是真实取证、Runner 或报告。

```java
switch (name) {
    case "runVerification" -> result = verify(args);
    case "submitReview" -> result = submit(args);
    default -> result = review.execute(name, args);
}
```

四个代码查询最终由 M2Review 的固定 switch 处理；default 不是任意反射调用。结果通过时限、大小和审计检查后，Session 才登记成功返回的代码 Evidence ID。磁盘上刚保存一个片段、但工具结果随后被拒绝，不算已返回源码。

verify 中检查 testId 必须先由本任务 TESTS 搜索返回，验证所引 Evidence，再对测试集合排序去重。相同集合可以复用同任务结果，并不每次都启动 Docker。Runner 的返回还要核对 reviewId 和 Target。

submit 中，Java 读取已登记的变更/源码 ID、实际验证记录，再构造 Finding；模型不能自填验证状态。接受候选的关键动作是：

```java
writeJson("candidate-report.json", report);
// 候选报告一旦接受，同一轮后续工具也被关闭；最终发布还要等待 Node 正常退出。
candidate = report;
return Map.of("accepted", true, "reviewId", id());
```

这时没有正式 report.json。候选被接受后不再允许新业务工具；AgentProcess 确认进程与统计后才调用 publish：

```java
if (closed || candidate == null) { throw new IllegalStateException("没有可发布的合法报告"); }
if (Instant.now().isAfter(deadline)) { throw new IllegalStateException("TASK_DEADLINE"); }
Path temporary = directory().resolve("report.md.tmp");
Files.writeString(temporary, candidate.markdown());
Files.move(temporary, directory().resolve("report.md"), StandardCopyOption.ATOMIC_MOVE);
writeJson("report.json", candidate);
closed = true;
```

之后 ReviewWorkflow 调用 ReviewJob.complete，检查两个正式文件及任务/提交绑定，再落盘完成状态。这是“先产物、后完成态”的 API 一致性，不是把多个文件变成数据库事务。

**P1 后的重要补充：** `ReviewSession.report` 将 changeIds 分到 diffEvidence，codeIds 分到 codeCoverage，借 [ReviewReport.CodeCoverage.from](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewReport.java) 计算实际范围。新 report 的顶层 summary/coverageNote 由 Java 生成；模型原文在 agentAnalysis，固定 coverageClaimsVerified=false。完整文件标记还要排除行范围缺口与末行仅返回前缀的情况。

例如 C02 的历史重放在当前实现中得到“1–20 / 63，局部文件”；FULL_FILE C04 的调用方只有 diff，不会变成源码完整读取。见 [ReviewCoverageTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewCoverageTest.java) 与 [P1 修复记录](C:/Users/skydusty/work/xm/docs/CodeGuard-P1修复与验证记录.md)。这两案是确定性工具参数重放，不是新一轮模型审查。

---

## 第四部分：把设计取舍讲清楚

### 4.1 双语言为什么有价值，也有代价？【必须掌握】

选择 Pi 是为了复用成熟的工具协议与循环；Java 保留已有后端技能、JGit/AST、状态和执行控制。完全用 Java 也可以构建 Agent，但自写协议会重复成熟能力，换框架又改变项目路线。全用 Node 能少一个进程边界，但 Java 分析能力仍需处理。

当前代价是两套构建、启动参数、错误和日志需要关联。HTTP 回调让这条边界容易追踪；并不证明双语言普遍优于单语言。这个项目的目标与已有模块使它成为合理选择。

### 4.2 自主性与权限边界如何共存？【必须掌握】

自主性体现在“读哪边源码、搜什么、是否测试、选什么测试、何时提交”。确定性逻辑体现在“仓库与版本固定、只能调用六工具、ID 必须可用、命令和资源固定、报告何时发布”。模型选择的是**已授予能力中的行动**，不能决定自己的权限范围。

因此系统提示只负责说明任务与规则，不能当安全隔离。SDK schema、Java 参数/任务检查和 Docker 各自守不同边界，不能用其中一层替代全部。

### 4.3 为什么只送一部分代码？【必须掌握】

全仓库既昂贵，也混入大量与改动无关的信息。Diff 启动 + 按需片段让模型把预算花在相关问题上，Evidence 保留来源。代价是模型可能提前收敛，没有继续找调用方；C03 就说明“工具存在”不保证“调查到位”。

片段裁剪不是复杂压缩，也不等于长期记忆。Java 能知道某些内容已经返回，但不能证明模型理解正确。P1 修复的目标正是把可核实事实与自然语言自述分开，而不是认证模型所有判断。

### 4.4 请求数、工具次数与容器次数为什么不同？【必须掌握】

一次模型响应可能有多个工具，也可能没有工具。有效提交后可以立即终止，不一定再请求模型；无效工具尝试也会计数。相同测试集合可能复用结果，工具调用不等于新容器。

C01 的 **6 个已注册工具名称**、**6 次调用**和**6 次模型请求**恰好都带“6”，却不是同一个概念：实际只用了 4 种工具，inspectCode 被调用 3 次；Docker 验证仅 1 组。Java 启动时直接生成 Diff 首页，也不是一次模型自主工具调用。

当前默认预算为16个模型请求、24次工具执行预算和240秒任务时限；统计还可能包含到达边界后被拒绝的工具尝试。普通工具 HTTP 等待最多4秒，验证回调最多200秒并受剩余时间约束，容器执行上限120秒。验证回调更长是为了覆盖镜像检查、创建、收集和清理，不表示容器可无界运行。先理解这些时限分属不同层，不必死记所有可配置上限。

### 4.5 为什么不能让“看起来结束了”代表完成？【必须掌握】

模型普通文本说“审查完毕”没有形成可验证的结构化结果。合法候选也可能遇到 Node 异常退出或超时。故完成条件依次包括：合法候选、正常退出、成功运行统计、仍在时限内、正式报告已发布、任务完成态持久化。某一项失败就保留原因和已有证据，不假装交付。

一个审查 worker 等 Node，一个独立测试 worker 执行容器。Node 的 HTTP 请求由服务器处理，状态查询不等长工具锁；测试 worker 不反向等持有 Session 锁的回调，因此不形成循环等待。**建议理解**这一等待图；队列容量、取消和重启的细枝末节留到并发章节。

---

## 第五部分：用真实 Trace 检验理解

### 5.1 固定这一个样本【建议理解】

- 历史任务：`de7b0150-57f7-49bf-a39a-3ad2637d2e3a`，2026-11-11，Trace 时间为 UTC。
- Base：`a94695d4ea50e518f9a73a777df652ae8a1daa7a`。
- Target：`f670468194f98320d3843126e4ac89235a03d74d`。
- 模型：qwen3.6-plus，历史提示版本 m6-v1。
- 资料入口：[job](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/queried-job.json)、[启动数据](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/initial-context.json)、[Agent Trace](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/agent-trace.jsonl)、[Java 工具 Trace](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/tool-trace.jsonl)。

下面时间取 Java 工具开始事件，不混用轮询采样时刻：

| UTC 时间 | 实际工具与结果 | 自主部分 / 固定执行及源码 |
|---|---|---|
| 07:41:49.876 | inspectCode TARGET，要求1起20行，实际返回生产文件1–6行 | 模型选参数；M2Review 从目标提交读取 |
| 07:41:51.898 | inspectCode BASE，实际返回1–6行 | 模型选择对照；Java 固定绑定 Base |
| 07:41:53.569 | searchEvidence TESTS，找到 DiscountPolicyTest | 模型选查询；Java 发现测试并登记 testId |
| 07:41:55.844 | inspectCode TARGET 测试，实际返回1–8行 | 模型补看断言；Java 返回源码证据 |
| 07:41:59.868 | runVerification，选择 example.DiscountPolicyTest | 模型提出假设；ReviewSession 校验，Runner 真实执行 |
| 07:42:16.108 | submitReview，提交1项风险，Java accepted=true | 模型形成判断；Java 验证引用、接受候选 |

源码映射分别对应 M2Review.execute/inspect、JavaCodeIndex.search、ReviewSession.verify/submit，以及之前讲过的 Node 适配层。记录不是从示例脚本预先安排的工具列表生成。

### 5.2 沿三个 ID 追一次闭环【建议理解】

第一次工具调用 callId 是 `call_8305d7d8c92441e7943331b4`。用它在 Node 的 tool_start 和 Java 的 tool_start/tool_end 中对照，得到 Target 源码 Evidence ID：

`39dca512-7fd2-4988-822e-9c9e21a738e5`。

查看 [对应证据文件](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/evidence/39dca512-7fd2-4988-822e-9c9e21a738e5.json)，可核对 TARGET、Commit、路径与1–6行。它证明代码片段来自哪里，不直接证明“风险严重程度 HIGH 正确”。

测试调用产生 verificationId：`ff731ce8-3738-437c-b4c3-75d949931dc3`。打开 [完整验证记录](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/verifications/ff731ce8-3738-437c-b4c3-75d949931dc3.json)：Target 匹配，tests=1、failures=1、errors=0，状态 TEST_FAILED，清理成功。失败摘要为 `includesThreshold: expected: <true> but was: <false>`。

验证记录耗时 5,802 ms，包含 Runner 的周边步骤；Node runtime 28,766 ms 已包含等待验证，不能把两者相加当总耗时。这是一次观测，不是延迟基准。历史统计为6请求、6工具、输入17,431/输出978 Token；[runtime-stats.json](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/runtime-stats.json) 可核对。

### 5.3 为什么这个轨迹很有教学价值？【必须掌握】

最后一轮模型 stopReason 仍是 toolUse，因为它调用了 submitReview；随后程序接受候选并结束，**没有第七次模型请求来写一段最终总结**。这展示了项目完成协议与普通聊天结束的区别。[workflow-trace.jsonl](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/workflow-trace.jsonl) 最终记录 COMPLETED；它不是由“测试通过”触发。

本案没有 findReferences，所有 inspect 都从首行开始，返回的 symbolId 为空；也没有翻看剩余 Diff 页。报告由 Java 列出更多变更路径，不代表模型调查过每个 hunk。因此它证明了一条边界问题的真实取证/验证链，不能证明完整调用图或全变更覆盖。

### 5.4 把三种证据分开【必须掌握】

| 结论 | 依据类型 | 能证明到哪里 |
|---|---|---|
| Qwen 确实多轮选择工具并拿到测试失败 | 历史真实 Trace + 实际 Verification + [API回查记录](C:/Users/skydusty/work/xm/eval/results/ast-real/C01/agent/api-checks.json) | 这一次发生的行动与结果 |
| 当前代码会隔离模型覆盖自述、正确计算局部范围 | P1 的 ReviewCoverageTest、重放报告和回归日志 | 确定性实现及历史参数重放，不是新模型行为 |
| 当前实现若获得相同源码范围，会生成相应 codeCoverage | 根据源码机制的推断 | 合理预期，不能声称已有修复后 C01 新运行 |

本轮只读这些资料，没有重新执行测试或模型。此前 P1 回归为68项 Java、10项 Node、3项统计测试通过；这是已有验证记录，不冒充教材编写时的新执行结果。

---

## 第六部分：整理成自己的理解

### 6.1 一张核心知识框架【必须掌握】

用三条线检查理解：

- **决策线：** 问题与可见上下文 → Qwen 的工具选择 → 新结果 → 下一轮判断。
- **执行线：** Pi execute → loopback HTTP → 当前 Session → Git/AST 或 Docker → 真实记录。
- **交付线：** 引用校验 → 候选报告 → Agent 正常结束 → 正式发布 → COMPLETED → 用户查询。

能画这三条线，并把 C01 的五类 ID 放到正确位置，比记住每个字段更重要。不得把执行线的确定性误解成决策线的语义正确性。

### 6.2 本章应达到什么水平？【建议理解】

不看教材，能解释一次工具结果为什么会影响下一轮；能在源码中找到 Node 入口、HTTP 入口和候选发布位置；能用一组 ID 从报告追到片段及测试。面对“既然测试失败，为什么任务完成”“证据有效，为什么报告仍可能错”，能分别从系统事实与模型判断回答。

暂时不要求独立实现 SymbolSolver、解析 TAR 或重写线程取消逻辑。下一阶段优先深入 Git/AST、Context 与 Evidence，再展开 Harness/Runner、并发恢复和 Evaluation；具体教材深度由与导师讨论后的薄弱点决定。

### 6.3 八个面试问题与回答要点

**1. 为什么 CodeGuard 不是单次 LLM 封装？【必须掌握】**

- 结果会反馈到后续模型请求，模型可以追加取证和验证。
- Pi 负责循环，Java 提供真实能力；不是固定跑六工具再总结。
- C01 的工具选择有真实 Trace；C03 则暴露探索不足，不承诺普遍正确。

**2. 为什么同时使用 Java、Node 和 Pi？【必须掌握】**

- Java 负责后端、分析、执行与事实；Node 是 SDK 运行环境，Pi 是其中的库。
- 复用成熟 Loop/协议而非自写；代价是两套构建与进程协调。

**3. 工具结果怎样返回模型？【必须掌握】**

- SDK 提供 callId，execute 调 Java，HTTP 返回后构造成 content。
- Pi 将关联的工具结果加入上下文，下一次 streamFn 才送模型；业务不手拼下一轮历史。

**4. 为什么模型请求数和工具数不一定相等？【必须掌握】**

- 一个模型响应可含零个或多个工具；提交接受后可直接结束。
- 工具尝试含被拒绝的调用，重复测试还可复用结果。
- C01 的6/6是巧合；六种工具也不是各调用一次。

**5. 模型知道一个测试类名，就能执行它吗？【必须掌握】**

- 不行，必须已由本任务 TESTS 返回，并通过 Target 和选择校验。
- 只能传受控参数，Java 构造固定容器命令；schema 不是唯一安全边界。

**6. submitReview 成功为什么还不能立即返回正式报告？【必须掌握】**

- accepted 表示候选合法，不保证子进程正常退出或仍在时限内。
- 发布文件后，任务层还核对报告绑定再持久化 COMPLETED；晚结果不能随意复活终态。

**7. TEST_FAILED 与 FAILED 有什么区别？【必须掌握】**

- 前者是选中测试的真实业务观察，后者是审查任务未正常交付。
- 编译/依赖缺失或没有执行到测试不算业务缺陷；在线 Target 失败不能单独作提交归因。

**8. Evidence ID 都正确，为什么还需要 P1 修复？【必须掌握】**

- 来源有效不等于模型对范围或业务语义的描述有效。
- 当前 Java 生成 codeCoverage，diff 不充当源码读取；原文在未核实 agentAnalysis。
- 它修复覆盖事实展示，不消除 C03 漏检，也不把小样本评测变成通用准确率。

### 6.4 两分钟讲解提纲【建议理解】

| 时间 | 讲解主线 |
|---|---|
| 0–20秒 | 输入本机仓库和两个提交，希望得到有证据、可验证的审查，而非只总结 Diff。 |
| 20–45秒 | Java 异步登记任务、准备提交事实；独立 Node 运行 Pi/Qwen，模型自主选受控工具。 |
| 45–75秒 | 用 C01 说明读前后代码、搜并读取已有测试、选择 Target 验证；Docker 得到真实失败。 |
| 75–100秒 | 模型提交结构化发现，Java 校验引用、形成候选，正常退出后发布；P1 后覆盖范围由 Java 生成。 |
| 100–120秒 | 说明价值与边界：真实工具/测试/证据闭环；仍有漏检，在线只测 Target，没有生成测试、长期 Memory 或通用准确率保证。 |

这是提纲而非背诵稿。向导师讲时应能在“谁做决定、谁执行、凭什么相信”三个问题间自然切换，再用真实文件验证自己的说法。
