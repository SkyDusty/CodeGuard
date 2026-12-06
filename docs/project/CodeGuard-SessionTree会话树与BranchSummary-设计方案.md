# CodeGuard · Session Tree 会话树与 Branch Summary 设计方案 v2（待审核）

> 状态：待用户审核。审核通过前不实现（用户明确：先定稿再写码）。
> v2 变更：①changePoints 按文件聚合（已核实 Change 为 hunk 级）且上限 4、单改动点短路走单线；②预算切分改 分支池 10/16 + 主线 6/8 + **未用预算回流主线**，单分支 4 请求 + 1 次 followUp 豁免；③分支工具集物理隔离（移除 submitReview、不开放 runVerification）；④异常分支降级摘要 + 未启动改动点 skipped 清单；⑤时间软预警不下放分支，全局剩余时间由分支调度器控制；⑥closedBranchIds 与 reviewAccepted 分离、branchId 由 Node 注入、初始证据锚点预登记。
> 定位：第二步。承接 steering/followUp 控制器；为第三步 Compaction 提供分支工作记忆基础。

---

## 1. 事实与边界（已核对）

- `pi-agent-core@1.5.1` **没有**原生会话树/分支/compaction。本方案是**自建编排层**：每个分支 = 一个独立 `Agent` 实例，树结构自己维护。简历表述必须是"自研轻量会话树（受 Pi Session Tree 启发）"。
- **`GitReview.Change` 是 hunk 级**（`GitReview.java:96-99`：每个 diff edit 一个 Change，同一文件 3 处改动 = 3 个 Change）。**调查点必须按 path 聚合成文件级**，否则割裂文件内上下文且重复烧 system prompt。
- 初始摘要已含首个变更的 Base/Target 完整证据（`M2Review.Summary`）；工具分发在 `ReviewSession.execute`；启动 JSON 在 `AgentProcess.java:33-36`。
- 证据与验证记录**任务级全局共享**；`VerificationTasks` 对同一组 testIds 已有结果复用（主线的验证去重基础）。
- Java 侧任务级 `reviewAccepted`（主线 submitReview）与分支关闭状态**必须分离**。

## 2. 设计原则

1. **编排确定性、探索自主性**：谁开分支 = Java（按**文件级**改动点拆）；分支内怎么查 = 模型自主。模型自主分叉留后续。
2. **主线不变性**：开关关闭时与现状一致（A/B 可比）；主线仍是现有完整流程（最终 `submitReview`、Java 校验、正式报告不变）。
3. **证据全局、上下文隔离**：跨分支关联靠主线汇总轮 + 证据回查。
4. **预算显式 + 可回流**：总预算 16/24/240s 不变；分支未用预算回流主线。
5. **验证收归主线**：分支纯静态取证 + 发现测试；Docker 验证只在主线阶段执行。
6. **可回放**：trace 行加 `branchId`（additive）+ `session-tree.jsonl` 记录生命周期。

## 3. 会话树数据结构

```ts
interface SessionNode {
  id: string;                 // "main" | "branch-<n>"
  parentId: string | null;    // 分支 parentId = "main"
  type: "main" | "branch";
  tag: string;                // 分支 = 文件级改动点标识 "MODIFY src/.../A.java"
  status: "pending" | "running" | "done" | "incomplete" | "skipped";
  summary: BranchSummary | null;
  evidenceIds: string[];      // 本分支轨迹中出现的 evidenceId（记账，回放用）
  verificationIds: string[];  // v1 恒为空（验证收归主线）；字段预留
  stats: { requests: number; toolCalls: number; inputTokens: number; outputTokens: number };
  endReason?: string;         // incomplete/skipped 时的原因（MODEL_BUDGET / TOOL_BUDGET / pool_exhausted）
  lastTextTail?: string;      // incomplete 时最后一段模型文本截断（≤500 字）
}
interface BranchSummary {
  branchId: string; tag: string;
  goal: string;               // ≤200
  conclusion: string;         // ≤800
  evidenceIds: string[];      // 1..6，Java 校验真实且属本任务；初始 diff 证据已预登记，可零额外取证合法提交
  testsFound: string[];       // 0..3，testId 须来自本任务 TESTS 检索；交由主线统一验证
  uncertainties: string;      // ≤400
}
```

落盘：`session-tree.jsonl`（`main_init → branch_start → branch_summary / branch_degraded / branch_skipped → branch_end → main_summary_submit`）+ 快照 `session-tree.json`。

## 4. 执行流程（串行：先分支、后主线）

```mermaid
flowchart TD
    A["Java：diff → hunk 级 Change → 按 path 聚合为文件级 changePoints（≤4）"] --> B{"changePoints.length ≤ 1 ?"}
    B -->|是| C["短路：走现有单线流程<br/>session-tree.jsonl 仅记 main 节点"]
    B -->|否| D["分支阶段：顺序执行文件级调查点"]
    D --> E["分支 Agent：独立实例<br/>工具 = 五个只读工具 + submitBranchSummary<br/>（物理移除 submitReview；不开放 runVerification）"]
    E --> F{"小结被 Java 接受？"}
    F -->|是| G["done，进下一分支"]
    F -->|异常/池耗尽| H["Node 合成降级摘要（incomplete）"]
    G --> I{"分支池/时间余量？"}
    H --> I
    I -->|有| D
    I -->|耗尽| J["未启动改动点标记 skipped(pool_exhausted) 并附初始 diff 摘要"]
    J --> K["主线阶段：初始摘要 + 全部分支小结（done/incomplete/skipped）"]
    K --> L["主线统一 runVerification（testsFound 去重）→ submitReview → 正式报告"]
```

- **分支用户消息**（Node 组装）：文件级变更目标（type/path/Base→Target 行范围）+ 该文件全部 hunk 的 Base/Target 证据片段（**evidenceId 预先写进消息**）+ 调查指引 + 结束约定（`submitBranchSummary`）。
- **分支系统提示** = 现有策略提示 + 分支约束段（"只调查一个改动点；证据全局共享；测试只发现不执行，用 testsFound 上报；结束用 submitBranchSummary"）。
- **主线上下文**：初始摘要 + 各分支小结（done 的完整小结 / incomplete 的降级摘要 / skipped 的"未调查清单+diff 摘要"），≤4 × ≤1.5KB。
- **分支调度器的时间控制**：每轮开新分支前检查全局剩余 deadline；**剩余 < 75s 时不再开新分支**，立即进入主线（剩余改动点标记 skipped(pool_exhausted 变体：deadline_low)）。
- **短路**：`changePoints.length <= 1` 时直接走单线（不开分支），session-tree.jsonl 只记 main 节点——避免单改动点 Commit 白付分支小结与重复前缀开销。

## 5. 分支工具集与 submitBranchSummary

| 项 | 设计 |
|---|---|
| 分支工具注册表 | `getChangeSummary / inspectCode / findReferences / searchEvidence` + `submitBranchSummary`。**物理移除 `submitReview` 与 `runVerification`**（注册表层面，不靠提示词约束） |
| schema | `{ goal≤200, conclusion≤800, evidenceIds[](1..6), testsFound[](0..3), uncertainties≤400 }` |
| branchId 注入 | `submitBranchSummary` 请求的 `branchId` 由 **Node 工具包装层自动注入**（模型不填、不能填错）；Java 校验 branchId 属于本任务当前分支 |
| Java 校验 | `ReviewSession.execute` 注册；evidenceIds 真实且属本任务；testsFound 为本任务 TESTS 检索已返回的 testId；接受后写入 `closedBranchIds`（**独立于任务级 reviewAccepted**），小结落盘 |
| 分支终止 | 分支 finishTurn：小结被接受 → end；硬预算耗尽 → 分支级 MODEL_BUDGET/TOOL_BUDGET → end（不设任务级 reason） |
| 分支内控制器 | 复用 steering/followUp：**只管分支请求/工具预算与重复检索纠偏；时间软预警不下放**（全局时间由调度器控制）。软预算阈值按基础预算 4 计算（60%→第 3 轮预警）；**被拒修正享受 1 次 followUp 豁免**（见 §6） |

## 6. 预算模型 v2（默认值，可配置、进评测）

| 池 | 默认 | 说明 |
|---|---|---|
| 总预算 | 16 请求 / 24 工具 / 240s | 不变 |
| 分支池 | ≤10 请求 / ≤16 工具 | 各分支顺序消耗；单分支上限 **4 请求 + 1 次 followUp 豁免**（有效 5）/ 7 工具 |
| 主线 | 6 请求 / 8 工具 + **分支池未用余额回流** | 分支少用时主线自动加额度，杜绝"分支只用 3 次、主线卡在 6"的浪费；总额永不超 16/24 |
| 调查点 | ≤4（文件级） | 超出合并为"其余变更"一个分支并标注截断 |
| 时间 | 全局 240s；分支调度器剩余 <75s 即切主线 | 单分支内不做时间软预警 |

- 分支请求计数 = 调查请求 + 小结提交 + 豁免轮。`requests >= 4` 且未提交小结 → 若 followUp 未发，豁免 1 次请求拉起补交；豁免用尽仍无合法小结 → 分支 MODEL_BUDGET 结束（降级摘要）。被拒的 submitBranchSummary 在第 4 轮发生 → followUp 豁免轮（第 5 轮）内修正，不会被硬停拦死。
- `runtime_end` 报全局合计；各分支 stats 单列。

## 7. 改动清单

### Java
| 文件 | 改动 |
|---|---|
| `M2Review` / `GitReview` | changePoints：**hunk 级 Change 按 path 聚合为文件级调查点**（同文件 hunks 合并，行范围取并集或保留 hunk 列表）；≤4，超出合并"其余变更"；每点附该文件全部 hunk 的 base/target 证据片段 |
| `EvidenceStore` | 组装 changePoints 时，**初始 diff 证据预先登记**（各点自带 evidenceId 落库，与现有变更证据同批处理） |
| `AgentProcess` | start JSON 增加 `changePoints`（含预登记 evidenceId）与 `sessionTree`（默认 off） |
| `ReviewSession` | 注册 `submitBranchSummary`（含 branchId 校验）；新增 `closedBranchIds: Set<String>` 与 `reviewAccepted` 分离；分支小结落盘 `branch-summaries/`；接受后仅关闭该分支，不影响主线工具 |
| `ReviewJobController`/报告 | 正式报告不变；可选 report.md 追加"分支调查记录"展示区 |

### Node
| 文件 | 改动 |
|---|---|
| `full-review.ts` | 抽公共 Agent 工厂；新增 `runBranchedReview`（开关路由 + **length≤1 短路**）；分支 Agent 注册表按 §5 组装 |
| `session-tree.ts`（新增） | 节点结构、JSONL 生命周期记录、分支调度（顺序 + 剩余时间检查）、**降级摘要合成**（incomplete）、skipped 清单 |
| `review-tools.ts` | `submitBranchSummary` schema（分支专用工具集入口） |
| `review-prompt.ts` | 分支系统提示约束段 + 分支用户消息模板 |
| `review-controller.ts` | 分支实例化：禁用时间软预警、分支版 followUp 文案、4+1 豁免计数 |
| trace | `branchId`（additive） |

## 8. 验收与测试

**Node 受控模型**
1. 开关 off + length≤1 短路：与现状行为一致（既有 21 项全绿 = 回归）。
2. 分支顺序执行与生命周期：session-tree.jsonl 记录 main_init → branch_start → branch_summary → branch_end → main_submit，时序严格。
3. 工具集物理隔离：分支 Agent 注册表无 submitReview/runVerification（受控模型调用未知工具 → SDK 拒绝计入预算）。
4. 小结被拒修正：假 evidenceId → 400 → followUp 豁免轮 → 修正重提成功；豁免用尽 → 降级摘要。
5. 降级摘要：分支 MODEL_BUDGET → incomplete 摘要含 evidenceIds + 最后文本截断 → 主线收到。
6. skipped 清单：分支池耗尽 → 未启动改动点 skipped(pool_exhausted) + diff 摘要注入主线；主线上下文断言包含"尚未调查"提示。
7. 预算回流：分支只用 3 请求 → 主线实际可用 6+7=13 请求上限（断言主线可超过 6 请求）。
8. 主线验证去重：分支 testsFound 汇总 → 主线 runVerification 同一组 testIds（callTool 断言只跑一次，复用语义由 Java 侧测试覆盖）。

**Java 测试**
- changePoints 文件级聚合（同文件 3 hunks → 1 点）、上限 4、证据预登记与 evidenceId 注入。
- submitBranchSummary 校验（假证据/未登记 testId/非法 branchId 拒绝；接受后 closedBranchIds 记录、reviewAccepted 不变、落盘）。
- 开关关闭时 start JSON 与现状一致（快照比对）。

**真实评测（与第三步 Compaction 合并）**
- 固定集 off/on 对比：检出/误报/证据回查/token/时间；重点盯 C03、C07、C09。

## 9. 风险与边界

1. **文件级分支仍可能拆断跨文件证据链**（C07：改的文件与调用方在不同分支）→ 主线汇总轮 + 小结 uncertainties + 主线回查；评测盯 C07；若检出回退，如实报告并评估"同包相邻文件合并分支"。
2. **成本上升**（分支 system prompt 重发 + 小结生成）→ 第三步 Compaction 的动机；评测报数字。
3. **小结是模型结构化输出**，可能漏线索 → schema 兜结构 + 主线补查（skipped/incomplete 清单强制主线优先核查）+ 评测看检出。
4. **分支静态取证可能不如"边查边验"**（C01 型"分支直接跑出失败"体验丢失）→ v1 接受：主线验证与分支发现解耦；若评测显示静态结论质量不足，v2 评估分支开放 runVerification + summary 加 verificationIds。
5. 顺序执行，不做并行；并行分支留后续。
6. 分支小结总长受启动上下文 128KB 上限约束（4×1.5KB 安全）。

## 10. 审核点（含已反馈项）

| # | 项 | 状态 |
|---|---|---|
| 1 | 调查点：文件级聚合、上限 4、超出合并"其余变更"；length≤1 短路走单线 | 待确认 |
| 2 | 预算：分支池 10/16、主线 6/8、未用回流主线；单分支 4+1 豁免 / 7 工具 | 待确认 |
| 3 | 顺序执行（不做并行） | 已同意 |
| 4 | 分支工具集物理隔离（无 submitReview / runVerification），验证收归主线 | 待确认（我的倾向：收归主线） |
| 5 | submitBranchSummary schema + branchId 由 Node 注入 + closedBranchIds 分离 | 待确认 |
| 6 | 开关默认 off | 已同意 |
| 7 | trace 加 branchId（additive）+ session-tree.jsonl 生命周期 | 已同意 |
| 8 | 降级摘要 + skipped(pool_exhausted) 清单 + 剩余 <75s 切主线 | 待确认 |
