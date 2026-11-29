# 02｜Git 变更分析、Context Engineering 与可追溯证据

前置：[01 主链路](C:/Users/skydusty/work/xm/docs/learning/01-Agent原理与系统主链路.md)。目标：解释模型读到的究竟是哪一版代码，以及“拿到证据”为什么不等于“判断正确”。

## 1. 问题：Diff 与当前工作区可能不是同一份代码【必须掌握】

假设 Target 里是 `amount > 100`，你在编辑器里已改回 `>=` 但没有提交。如果系统先按 Commit 计算 Diff，再通过普通 Files.readString 读工作区，就会把两个不同版本拼进同一次审查。模型再聪明也无法修复这个输入矛盾。

当前实现从 Git 对象库读取 Base/Target 的提交树。Commit 指向 tree，tree 记录路径与 blob，blob 是文件内容。源码、行号与快照均来自这些对象；不 checkout，也不靠当前工作区源码。

入口为 [GitReview.load](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/GitReview.java)。阅读顺序：`commit → readTree → diff.scan → range`。无需先理解 Git 的压缩格式。

关键摘录：

```java
RevCommit base = commit(commits, baseSha);
RevCommit target = commit(commits, targetSha);
var before = readTree(repo, base, null);
var after = readTree(repo, target, snapshot);
```

Base 内容供对照；Target 还导出 `pom.xml` 和 `src/` 到本任务 snapshot。后续测试复用这份快照，因此取证与执行绑定同一 Target。

**取舍：** 只支持常规本地 Git 仓库；worktree 重定向、对象 alternates 等不在当前支持范围。它换取可追踪的对象来源，不是通用 Git 托管服务。

## 2. Diff 的行号为什么两边分别保存【必须掌握】

JGit 编辑区间是零基、左闭右开。例如 `[3,5)` 表示原文件第 4、5 行，转为一基闭区间是 `4–5`。

实际 `range`：

```java
return begin == end ? null : new LineRange(begin + 1, end);
```

空范围用 null 表示：新增内容在 Base 侧可能没有对应行，删除内容在 Target 侧可能没有对应行。不能强行给删除代码标一个 Target 行号。

实现按 hunk 保存 ADD/MODIFY/DELETE；`diff.setDetectRenames(false)`，因此不要声称识别 Git rename。方法改名可以通过前后源码和调用方分析，但那与 Git 文件 rename 检测不同。

`M2Review.summary` 每页返回一个有界 hunk，带 `totalHunks/nextCursor`；初始模型只拿首页。Diff 证据最多取 6 行、约 400 个 JSON 转义后内容字节。**初始摘要不是整个提交的完整 Diff。** Agent 若不翻页，可能遗漏其他变更，这是信息预算的真实代价。

## 3. AST 做什么，SymbolSolver 又做什么【必须掌握】

AST 把 Java 源码组织为语法节点，能够定位声明的起止行。它知道哪里是一个方法，却不天然知道 `policy.value()` 的 policy 到底是哪种类型。

SymbolSolver 在有限类型来源下解析符号。项目配置：

- Java 17 解析级别。
- `ReflectionTypeSolver(true)` 提供 JRE 类型。
- Target 快照的 `src/main/java`、`src/test/java` 为源码类型来源。
- 没有为任意项目下载/装载全部外部依赖，也没有构建全量调用图。

在 [JavaCodeIndex.locate](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/JavaCodeIndex.java)，只有请求行落在唯一方法范围内，才给出方法名和范围。Target 标准源码目录的方法可返回 symbolId；Base 不提供可查询的 Target ID。

这解释了一个常见现象：从第 1 行 package 读代码，片段可能包含方法，但定位点没有落在方法里，所以 `method/symbolId` 仍为空。应优先根据 hunk 起始行定位，而不是“只要片段里有方法就一定获得 ID”。

`references(symbolId, limit)` 的流程：

1. 用工具实际发出的 symbolId 找到目标方法；拒绝未知 ID。
2. 尝试解析目标与调用点的 qualified signature。
3. 签名确实相同，标 `RESOLVED`。
4. 解析不了而同名、参数数量相同，标 `CANDIDATE`。
5. 附带 scannedFiles、unresolvedCount、unparsedFiles、truncated。

**同名同参数数量不证明同一个方法。** 重载、缺失依赖、反射、动态派发都限制这种查询。没有 BFS 调用链遍历，没有递归计算传递影响。

**真实模型表现：** CR 实验 5 次引用查询仅 1 次成功；62 次成功 inspect 只有 1 次方法定位非空。工具的确定性能力由测试证明，不能据此宣传模型稳定使用了 AST。见 [CR 对照报告](C:/Users/skydusty/work/xm/docs/CodeGuard-CR策略对照报告.md)。

## 4. Context Engineering 的最小实现【必须掌握】

这里的 Context Engineering 是选择和组织送给模型的信息，而不是发明一种压缩算法。

```mermaid
flowchart TD
    A["Commit Diff 首页"] --> B["模型选择调查位置"]
    B --> C["inspectCode：方法或行窗口"]
    B --> D["findReferences / SOURCE / TESTS"]
    D --> B
    C --> E["行数与内容字节裁剪"]
    E --> F["保存 Evidence，返回工具结果"]
    F --> G["Pi 接入会话历史"]
    G --> B
```

[inspect](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/M2Review.java) 的当前规则：

| 模式 | 返回范围 | 内容预算 |
|---|---|---|
| AST 默认 | 方法范围；定位不到则行窗口；方法过长回到请求行开始的窗口 | 最多 60 行，内容约 1,600 JSON 转义字节 |
| FULL_FILE 对照 | 尝试从首行返回候选文件；预算不足且未覆盖请求行时从请求行起取 | 最多 350 行，内容约 12,000 JSON 转义字节 |

外围还有响应序列化上限：通常 4,096 字节；FULL_FILE inspect 和验证响应 16,384 字节。内容上限不是总 HTTP 响应大小，也不是 Token 精确计数。

`clip` 优先保留完整行；第一行特别长时返回它的前缀，并标 `partialLastLine`。这样既有限制，又不把半行冒充完整源码。

工具返回 `truncated=false` 只说明请求的方法/窗口没有再被截短。20 行窗口可以完整返回，但文件仍有 63 行。是否完整文件另看 `fileLineCount/completeFile`。

无需向量库的原因：用户已经给出仓库和 Commit，路径、符号和字面搜索足以覆盖当前小型任务。引入向量召回并不能自动解决 C03 “根本没继续查调用方”的决策问题。

## 5. Context、Session、Evidence Store 不要混用【必须掌握】

| 名称 | 生命周期与职责 | 不承担什么 |
|---|---|---|
| Pi 会话上下文 | Node 任务期间的系统提示、用户初始消息、模型输出和工具结果 | 不等于持久化事实数据库 |
| Java ReviewSession | 当前任务的已返回证据、测试白名单、预算、候选报告与关闭状态 | 不实现 LLM 推理循环 |
| EvidenceStore | 任务目录下不可覆盖的证据 JSON；保存版本、路径、行号、片段、blobId | 不自动召回、不做长期记忆、不判断语义 |

[EvidenceStore.save/read](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/EvidenceStore.java) 生成 UUID，按 `任务/evidence/ID.json` 保存并以 CREATE_NEW 写入。读取要求规范 UUID；工具读源码仍受 Git 路径和提交映射控制，而非任意宿主路径。

三个易混 ID：

- `symbolId`：查询 Target 方法引用的标识，不是证据 ID。
- `testId`：当前实现为测试类全限定名，不是任意命令或单个测试方法。
- `evidenceId`：某次版本绑定片段的存储标识，报告引用它。

同一片段重复读取可能得到多个 Evidence ID；UUID 唯一不意味着内容去重，也不是加密签名。

## 6. P1 修复：谁能宣称“读过完整源码”【必须掌握】

历史 C02 中，模型只读了 63 行文件的 1–20 行，却可能在自由文本说“完整上下文”。如果 Java 直接展示 coverageNote 为客观事实，就把模型自述当成了执行记录。

现在 [ReviewSession.execute/report](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewSession.java) 采取两步：

1. 源码证据落盘后，还要通过时间、响应大小和审计检查，才加入 `codeIds`。仅磁盘有文件不算已成功返回。
2. 报告按 codeIds 分组，用 Commit 原文重新计算覆盖范围；Diff 证据放 `diffEvidence`，模型自述放 `agentAnalysis`，其中 `coverageClaimsVerified=false`。

[CodeCoverage.from](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewReport.java) 合并同侧同文件的真实完整行：

```java
int through = 0;
for (var read : reads) {
    if (read.startLine() <= through + 1) {
        through = Math.max(through,
                read.endLine() - (read.partialLastLine() ? 1 : 0));
    }
}
```

这是已排序范围的并集前沿。读 1–20 和 21–63 可以覆盖 63 行；读 1–20 和 22–63 缺第21行，不完整。末行只返回前缀时，该行不能计入完整覆盖。

FULL_FILE C04 中，只在 Diff 出现、没有成功 inspect 的 CustomerProfileService 不能列为完整读取。**FULL_FILE 是返回策略名称，不是自动扫描全仓库。**

更精确地说，这记录的是 Java 成功工具返回的范围；不能证明模型实际理解了每一行，也不是网络接收确认协议。没有语义裁判或防幻觉保证。

## 7. 源码与验证入口【建议理解】

| 先读 | 证明哪一层 |
|---|---|
| [M2ReviewTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/M2ReviewTest.java) | 两提交、工作区独立性、定位/查询、证据和路径边界 |
| [ContextModeTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ContextModeTest.java) | 两种返回模式和裁剪约束 |
| [ReviewCoverageTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewCoverageTest.java) | 历史参数重放、63行局部窗口、Diff-only 文件、分段/半行、拒绝结果 |
| [ContractReviewTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ContractReviewTest.java) | C03 实际方法定位、解析调用方与邻近契约 |
| [C02 新回归 Trace](C:/Users/skydusty/work/xm/eval/contract/results/frozen-live/7-contract-v1/runs/C02/agent/tool-trace.jsonl) | 真实模型先错用 ID，再取得真实 symbolId 查询成功 |

P1 测试重放历史取证参数，但不重跑模型和历史验证工具；这与真实模型运行是不同证据。

## 8. 小练习与面试表达

**练习一：** 任选 report.evidence 一项，按 commit/path 用 `git show` 查原文并对照行号。答案应能说明文件来自 Base 还是 Target，而非当前编辑器。

**练习二：** 在 ReviewCoverageTest 找到 `historicalFullFileC04NeverCountsDiffOnlyCallerAsInspectedSource`，解释为何 Diff 中有文件而 codeCoverage 中没有它。

**练习三：** 读 C02 新 Trace，找出第一次失败的 symbolId 与后续正确 ID。不要自己用方法签名拼接这个参数。

追问要点：

- **为什么不直接读仓库文件？** 工作区可能脏，必须与 Commit 一致。
- **为什么有 ID 还会误报？** ID 验证来源，业务关联和影响仍是模型判断。
- **为什么截断不只是 substring？** 先按 hunk/AST/窗口选范围，再保留行坐标、字节限制与回查；不把普通裁剪包装成复杂压缩。
- **完整覆盖是否等于完整审查？** 只证明源码范围曾返回，不证明推理充分。

本章掌握标准：能画出“提交对象 → Source → Inspection → Evidence → codeCoverage”的数据流，并解释每层保留了什么事实。

