// 软引导控制器：纯函数决策 + 显式记账。由 full-review.ts 的 finishTurn 调用。
// 职责边界：只做 steering（轮次边界软引导）与 followUp（收敛后交付门禁补漏）的决策，
// 不承担硬边界（预算/截止/已接受仍由 beforeToolCall + finishTurn 的 end + abort 兜底）。

export interface ControllerLimits {
  maxModelRequests: number;
  maxToolCalls: number;
  deadlineEpochMs: number;
  startedAtMs: number;
}

export interface ControllerState {
  seenReadKeys: Map<string, number>; // 只读查询 key → 出现次数（整次运行累计）
  steeringSent: Set<string>;         // 已发 steering 的 key（duplicate:<key> 或 softBudget）
  duplicateSteeringCount: number;    // 重复纠偏已发次数（总上限 maxDuplicateSteerings）
  softBudgetWarned: boolean;         // 软预算预警只发一次
  followUpSent: boolean;             // followUp 只发一次
  lastSubmitRejection: string | null;// 最近一次 submitReview 被拒的可读原因（整次运行保留，accepted 时清空）
  maxDuplicateSteerings: number;     // 重复纠偏总上限（v1 = 2）
}

export function createControllerState(): ControllerState {
  return {
    seenReadKeys: new Map(),
    steeringSent: new Set(),
    duplicateSteeringCount: 0,
    softBudgetWarned: false,
    followUpSent: false,
    lastSubmitRejection: null,
    maxDuplicateSteerings: 2,
  };
}

/** 只读查询 key：纳入全部影响返回内容的参数；非只读工具返回 null。 */
export function normalizeReadKey(name: string, args: unknown): string | null {
  if (!args || typeof args !== "object") return null;
  const a = args as Record<string, unknown>;
  const s = (v: unknown) => (v === undefined || v === null ? "-" : String(v));
  switch (name) {
    case "inspectCode":
      return `inspectCode:${s(a.side)}:${s(a.path)}:${s(a.startLine)}:${s(a.lineCount)}`;
    case "searchEvidence":
      return `searchEvidence:${s(a.scope)}:${s(a.query)}:${s(a.limit)}`;
    case "findReferences":
      return `findReferences:${s(a.symbolId)}:${s(a.limit)}`;
    case "getChangeSummary":
      return `getChangeSummary:${s(a.cursor ?? "first")}`;
    default:
      return null;
  }
}

/** 截止预警阈值：min(60s, 总超时×25%)，防止总超时本就 ≤60s 时第 1 轮即误触。 */
export function softDeadlineWarningMs(limits: ControllerLimits): number {
  const total = Math.max(0, limits.deadlineEpochMs - limits.startedAtMs);
  return Math.min(60_000, Math.floor(total * 0.25));
}

export interface SteeringSignal {
  kind: "duplicate" | "softBudget";
  key: string;
  message: string;
}

/** 纯决策：只读 state/limits/counters，不修改状态。opts.deadlineWarning=false 用于分支（时间归调度器管）。 */
export function steeringDecision(
  state: ControllerState,
  limits: ControllerLimits,
  nowMs: number,
  requests: number,
  toolCalls: number,
  opts?: { deadlineWarning?: boolean },
): SteeringSignal | null {
  // 1) 重复检索纠偏优先（整次运行累计，能抓 A→B→A 交替重复）
  for (const [key, count] of state.seenReadKeys) {
    if (count >= 2 && !state.steeringSent.has(`duplicate:${key}`)
        && state.duplicateSteeringCount < state.maxDuplicateSteerings) {
      return { kind: "duplicate", key, message: duplicateMessage(key) };
    }
  }
  // 2) 软预算预警（全局一次）
  if (!state.softBudgetWarned) {
    const warnRequests = Math.ceil(limits.maxModelRequests * 0.6);
    const warnToolCalls = Math.ceil(limits.maxToolCalls * 0.75);
    const deadlineHit = opts?.deadlineWarning !== false && limits.deadlineEpochMs - nowMs < softDeadlineWarningMs(limits);
    if (requests >= warnRequests || toolCalls >= warnToolCalls || deadlineHit) {
      return { kind: "softBudget", key: "softBudget", message: softBudgetMessage(requests, limits.maxModelRequests) };
    }
  }
  return null;
}

export interface FollowUpSignal {
  kind: "missing" | "rejected";
  message: string;
}

/** hasToolCalls=false 时才应调用（互斥分流由 finishTurn 保证）。纯决策。 */
export function followUpDecision(
  state: ControllerState,
  accepted: boolean,
  hasReason: boolean,
): FollowUpSignal | null {
  if (accepted || hasReason || state.followUpSent) return null;
  if (state.lastSubmitRejection) {
    return { kind: "rejected", message: rejectedFollowUpMessage(state.lastSubmitRejection) };
  }
  return { kind: "missing", message: missingFollowUpMessage };
}

/** 显式记账：调用方在消息实际入队后调用。 */
export function markSteeringSent(state: ControllerState, signal: SteeringSignal): void {
  if (signal.kind === "softBudget") {
    state.softBudgetWarned = true;
    state.steeringSent.add("softBudget");
  } else {
    state.steeringSent.add(`duplicate:${signal.key}`);
    state.duplicateSteeringCount++;
  }
}

/** 只读查询记账：仅在 tool_execution_end 且非 error 时由调用方调用。 */
export function recordReadKey(state: ControllerState, name: string, args: unknown): void {
  const key = normalizeReadKey(name, args);
  if (key) state.seenReadKeys.set(key, (state.seenReadKeys.get(key) ?? 0) + 1);
}

// —— 文案模板 ——

export function duplicateMessage(key: string): string {
  return `你已多次执行相同的只读查询（${key}），提交树不变、返回内容一致。请停止重复，改用 findReferences / searchEvidence 找新线索，或直接提交 submitReview。`;
}

export function softBudgetMessage(used: number, max: number): string {
  return `剩余预算有限（已用 ${used}/${max} 次请求）。请优先基于已收集证据提交 submitReview；若仍需取证，用最少步骤完成。`;
}

export const missingFollowUpMessage =
  "尚未收到合法 submitReview。请使用已有证据提交结构化结果；如仍需取证，可使用剩余预算。不要用普通文本代替提交。";

export function rejectedFollowUpMessage(reason: string): string {
  return `你此前的提交曾因“${reason}”被拒绝，且至今尚未重新提交合法结果。请据此修正后重新调用 submitReview；证据不足可继续补查。`;
}

// —— 分支专用文案（分支终结工具为 submitBranchSummary，时间软预警不下放分支） ——

export function branchMissingFollowUpMessage(): string {
  return "本分支调查尚未提交小结。请调用 submitBranchSummary 提交结构化小结（goal/conclusion/evidenceIds/testsFound/uncertainties），不要调用 submitReview。";
}

export function branchRejectedFollowUpMessage(reason: string): string {
  return `你的分支小结曾因“${reason}”被拒绝，且尚未重新提交。请修正后重新调用 submitBranchSummary。`;
}

export function branchLastChanceSteerMessage(): string {
  return "已进入本分支最后一次请求。请立即调用 submitBranchSummary 提交结构化小结，不要再调用其他工具。";
}
