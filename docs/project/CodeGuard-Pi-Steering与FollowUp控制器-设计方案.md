# CodeGuard · Steering / Follow-up 控制器设计方案 v3（已审核）

> 状态：**已审核（2026-12-06）**，进入实现。
> v3 变更：①finishTurn 按本轮是否含工具调用做 **steering/followUp 严格互斥分流**；②seenReadKeys 改为 **tool_execution_end 且非 error** 时记账；③截止预警阈值改为 `min(60s, 总超时×25%)` 防短超时误触。§9 审核点已全部确认。
> 范围：仅 steering + followUp 控制器。不含 Session Tree / Branch Summary / Compaction（后续方案）。

---

## 1. 现状与已核实事实

### 1.1 当前实现（full-review.ts）

| 机制 | 当前 | 行号 |
|---|---|---|
| 硬工具预算 | `beforeToolCall`：`accepted`/`reason`/`toolCalls>max` 时 `{block,terminate}` | 83–91 |
| 硬请求预算 | `finishTurn`：`requests>=max` → `reason=MODEL_BUDGET`，`end` | 93–97 |
| 截止 | `setTimeout`→`abort()`→`TASK_DEADLINE` | 141 |
| 补提示 | 主 `prompt()` 后再 `prompt("尚未收到…")`（手写 followUp） | 150–153 |
| 事件 | `subscribe` 累计 `tool_execution_start/end`、`message_end` usage | 118–140 |

### 1.2 Pi 1.5.1 真实调用链（已读 `dist/agent-loop.js`、`dist/agent.js` 确认）

```
runLoop:
  finishTurn(lastCompletedTurn)                      # agent-loop.js:184  ← 硬终止决策
  → 若 action="end" 则返回
  → getSteeringMessages()（= steeringQueue.drain()）  # :191
  → 内层循环条件 = hasMoreToolCalls || steering 非空  # 队列非空自动续跑
  → 内层退出后 getFollowUpMessages()（= followUpQueue.drain()） # :197
  → followUp 非空 → 外层 continue（自动续跑）
```

**结论（决定设计）**：
1. steering 在**轮次边界**注入（finishTurn 之后、下一轮请求之前），不是"工具执行间隙"。
2. `finishTurn` **先于** `getSteeringMessages` 执行；steering/followUp 队列非空时循环**自动续跑**，`finishTurn` 返回 `continue` 是多余的（且会在消息消费完后制造空 Turn）。
3. 正确用法 = **push API**：`agent.steer(msg)` / `agent.followUp(msg)` 入队；Agent 内部用 `drain()`（`one-at-a-time` 默认）消费。我们**不需要**实现 `getSteeringMessages/getFollowUpMessages` 钩子。
4. 真正"拦截本轮剩余调用"的仍是 `beforeToolCall{block,terminate}`——与 steering 无关。

---

## 2. 设计原则

1. **软硬分层**：硬边界（预算/截止/已接受）仍由 `beforeToolCall + finishTurn + abort` 兜底，语义不变；steering 只做软引导。
2. **复用 Java 门禁**：followUp 不重写校验，只转达 Java 已返回的拒绝原因并拉起一轮补交。
3. **契约不变**：`ReviewStart`、工具 schema、Java 侧、Trace 既有字段全不动。
4. **可回放**：steering/followUp 触发原因与消息摘要写入 Trace。
5. **push API**：全部用 `agent.steer()/agent.followUp()`；`finishTurn` 只返回 `end` 或 `undefined`，永不返回 `continue`。

---

## 3. 核心设计

### 3.1 控制器状态（`agent-runtime/src/review-controller.ts`，纯函数 + 状态结构）

```ts
interface ControllerState {
  requests: number;
  toolCalls: number;
  seenReadKeys: Map<string, number>;   // 只读查询 key → 出现次数（整次运行累计）
  steeringSent: Set<string>;           // 已发 steering 的 key（去重粒度见 3.2）
  duplicateSteeringCount: number;      // 重复纠偏已发次数（总上限 2）
  softBudgetWarned: boolean;           // 软预算预警只发一次
  followUpSent: boolean;               // followUp 只发一次
  lastSubmitRejection: string | null;  // 最近一次 submitReview 被拒的可读原因（整次运行保留，仅 accepted 时清空）
}
```

**只读 key 归一（纳入全部影响返回内容的参数）**：
- `inspectCode` → `inspectCode:${side}:${path}:${startLine}:${lineCount ?? "-"}`（行号区间纳入，避免 1–100 与 101–200 误判）
- `searchEvidence` → `searchEvidence:${scope}:${query}:${limit ?? "-"}`
- `findReferences` → `findReferences:${symbolId}:${limit ?? "-"}`
- `getChangeSummary` → `getChangeSummary:${cursor ?? "first"}`
- `runVerification` / `submitReview` → **不参与**（非只读；验证按 testIds 幂等，提交是目标）

### 3.2 Steering（软引导，push API，轮次边界注入）

- 决策在 `finishTurn` 内完成（此时 `requests/toolCalls/seenReadKeys` 等闭包状态最新），有消息则 `agent.steer(msg)` 入队，由循环在 :191 消费并自动续跑。
- `steeringMode` 用默认 `one-at-a-time`（每轮至多一条）。
- **记账时机**：`seenReadKeys` 在 `tool_execution_end` 且 `isError === false` 时累加（不在 `tool_execution_start` 记），避免只读工具偶发失败→重试被误判为重复探索。
- **触发规则**：
  1. **重复检索纠偏（优先）**：某只读 key 出现次数 `>= 2`（整次运行累计；提交树只读不变，完全相同的只读查询第二次起即为无效探索，能抓住 A→B→A 交替重复）。
     - 去重粒度：`steeringSent` 记 `duplicate:${key}`（同一 key 只纠一次）。
     - 总上限：`duplicateSteeringCount < 2`（第 3 轮纠完、第 9 轮换文件又卡仍可再纠一次）。
  2. **软预算预警**：`requests >= ceil(max*0.6)` 或 `toolCalls >= ceil(max*0.75)` 或 `deadlineRemaining < min(60_000, floor(总超时×0.25))`；全局只发一次（`softBudgetWarned`）。时间阈值取两者较小值，防止总超时本就 ≤60s 时第 1 轮即误触。
- 软预警**不写 `reason`**（不是失败）；仅入队消息 + 记 trace。

### 3.3 Follow-up（收敛后交付门禁补漏，push API）

- 决策在 `finishTurn` 内：本轮 assistant 消息**不含 toolCall**（模型自然停止）、`!accepted && !reason && !followUpSent` → `agent.followUp(msg)` 入队、`followUpSent=true`。
- `followUpMode` 默认 `one-at-a-time`；v1 只补一次（与现状对齐）。
- **两类文案**（按 `lastSubmitRejection` 是否为空）：
  - 未提交过：现有提醒文案。
  - 曾被拒：见 §4（强调"曾因 X 被拒且尚未重新提交"）。
- `lastSubmitRejection` 的捕获与保留：
  - 在 `execute()` 里：`submitReview` 返回 `accepted===false` → 记原因；`accepted===true` → 清空。
  - 在 `catch` 里：submitReview 走 HTTP 400 校验失败路径 → 记 Java 返回的可读错误。
  - **整次运行保留，不因后续其他工具调用成功而清空**——覆盖"第 4 轮被拒→补查 5 轮→忘记重交→文本结束"的边界。
- 补交后仍未合法提交 → `result.reason` 仍为 `MISSING_SUBMISSION`（现状语义不变）。

### 3.4 finishTurn（改造后：硬终止 + steering/followUp 严格互斥）

```ts
finishTurn: (turn) => {
  if (accepted || reason) return { action: "end" };
  if (requests >= start.maxModelRequests) { reason = "MODEL_BUDGET"; return { action: "end" }; }
  // —— 二选一分流：探索中 vs 收敛中，两条通道结构上互斥 ——
  if (hasToolCalls(turn)) {
    maybeSteer();           // 模型仍在探索：只做软引导（预算预警/重复纠偏）
  } else {
    maybeFollowUp(turn);    // 模型准备收敛：只走交付门禁补漏
  }
  return undefined;  // 永不返回 continue（已验证：队列自动续跑）
}
```

- `hasToolCalls(turn)` = 本轮 assistant message 的 content 含 `toolCall` 块。
- 互斥保证：不会同轮既入 steering 又入 followUp；不会用旧"未提交"文案冲掉 `lastSubmitRejection`；`followUpSent` 只在该走 followUp 时置位。
- 边界：模型被拒后"继续补查了 5 轮"→这些轮都 `hasToolCalls=true`→只走 steering（可能命中预算预警，合理）；最后"文本结束"轮 `hasToolCalls=false`→走 followUp（带 lastSubmitRejection 文案）。语义正确。

### 3.5 beforeToolCall（保持 100% 纯硬边界）

- 保持现有 `{block:true, terminate:true}` 逻辑，**不加任何软信号**（软预算/纠偏统一收口在 controller）。评审意见 3 采纳：`toolCalls==max-1` 会被 75% 阈值先命中、`剩余<5s` 时 steering 来不及返回，两者都是死代码，删除。

### 3.6 Trace 与结果

- 新增 trace 事件：`steering_queued`（kind: duplicate|softBudget，key + 消息摘要前 200 字）、`followup_queued`（kind: missing|rejected，原因）、`soft_budget_warning`。
- `runtime_end` 统计字段不变；软预警不计入 `reason`。

---

## 4. 消息模板

- **软预算预警**：`剩余预算有限（已用 {r}/{R} 次请求）。请优先基于已收集证据提交 submitReview；若仍需取证，用最少步骤完成。`
- **重复检索纠偏**：`你已多次执行相同的只读查询（{tool} {key}），提交树不变、返回内容一致。请停止重复，改用 findReferences / searchEvidence 找新线索，或直接提交 submitReview。`
- **followUp 未提交**：`尚未收到合法 submitReview。请使用已有证据提交结构化结果；如仍需取证，可使用剩余预算。不要用普通文本代替提交。`
- **followUp 曾被拒**：`你此前的提交曾因“{reason}”被拒绝，且至今尚未重新提交合法结果。请据此修正后重新调用 submitReview；证据不足可继续补查。`

---

## 5. 改动文件清单

| 文件 | 改动 |
|---|---|
| `agent-runtime/src/review-controller.ts`（新增） | 状态结构 + 纯函数（normalizeReadKey / steeringDecision / followUpDecision） |
| `agent-runtime/src/full-review.ts` | 接入 controller；`subscribe` 喂 seenReadKeys/requests/toolCalls/lastSubmitRejection；改 `finishTurn`（入队 + 硬终止）；删手写二次 `prompt()`；主循环只保留一次 `agent.prompt(initial)`；加 trace |
| `agent-runtime/test/review-controller.test.mjs`（新增） | 纯函数单测（normalize/decision） |
| `agent-runtime/test/full-review.test.mjs`（扩展） | 受控模型端到端（含交替重复、按 key 去重、finishTurn 不 continue 仍能续跑） |
| Java 侧 | **不改** |

---

## 6. 验收目标（Node 受控模型测试）

| 用例 | 预期 |
|---|---|
| 软预算预警 | 请求数达 60% 后收到 steering；继续超限仍 `MODEL_BUDGET` 硬停 |
| 交替重复 | A→B→A 触发重复纠偏（Set 命中，非"连续 2 次"） |
| 按 key 去重 + 上限 | 同一 key 只纠一次；不同 key 可纠第二次；第 3 次起不再纠 |
| 行号区间不误判 | inspectCode 同 path 不同行区间 = 不同 key，不触发 |
| followUp 补交 | 首轮收敛未提交 → followUp → 模型补交 → accepted |
| followUp 曾被拒 | 第 N 轮被拒（accepted:false 或 400）→ 补查后文本结束 → followUp 带"曾被拒"文案 → 重提成功 |
| finishTurn 不 continue 仍续跑 | 受控模型收敛后 followUp 仍被注入（证明队列自动续跑，非手动 continue） |
| 硬边界不回退 | 超预算/TASK_DEADLINE/REVIEW_CLOSED 行为与现状一致 |
| 回归 | `npm test` 既有 11 项全绿 |

---

## 7. 排除范围

- ❌ Session Tree / Branch Summary / Compaction（后续方案）。
- ❌ 修改 Java 门禁、工具 schema、ReviewStart 契约。
- ❌ 新增 HTTP 能力、破坏性 Trace 变更。

---

## 8. 风险与边界

1. **steering 可能"越纠越乱"**：重复检索是启发式，真实模型未必按指令收敛。→ 重跑固定对照集对比（下一步），无收益如实报告。
2. **阈值与上限是经验值**（60%/75%/60s/重复≥2/纠偏上限 2），v1 固定并注释，不宣称最优。
3. **lastSubmitRejection 依赖 submitReview 拒绝的可读消息**：实现时先确认 Java 返回形态（200-accepted:false vs 400），统一归一后记原因；形态对不上就用通用文案兜底。
4. **followUp v1 只补一次**，与现状严格对齐；增强到"逐 finding 门禁"留后续。

---

## 9. 审核结论（已全部确认）

1. ✅ 阈值/上限默认值（60%/75%/60s/重复≥2/纠偏上限 2）——接受为 v1 基准；若 maxModelRequests 配到 15+，待重跑对照集观察是否过早收敛再微调。
2. ✅ followUp v1 只补一次。
3. ✅ 独立 `review-controller.ts` 纯函数。
4. ✅ 软预警不写 reason、不进失败语义。
5. ✅ push API + finishTurn 不返回 continue（端到端验收用例锁死）。
