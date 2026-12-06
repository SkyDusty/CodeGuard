// 自研轻量会话树编排（受 Pi Session Tree 设计启发）：分支顺序调度 + 分支 Agent + 降级摘要 + 预算池。
import { Agent, type AgentTool, type AgentMessage, type StreamFn } from "@earendil-works/pi-agent-core";
import { createQwen } from "./qwen.js";
import { branchToolsForStrategy } from "./review-tools.js";
import { reviewStrategy, branchPromptSuffix, branchUserMessage } from "./review-prompt.js";
import {
  createControllerState, steeringDecision, markSteeringSent, recordReadKey,
  branchMissingFollowUpMessage, branchRejectedFollowUpMessage, branchLastChanceSteerMessage,
  type ControllerLimits, type ControllerState,
} from "./review-controller.js";

export interface ChangePointInput {
  branchId: string; type: string; path: string; files?: string[];
  baseRanges?: { startLine: number; endLine: number }[]; targetRanges?: { startLine: number; endLine: number }[];
  base?: { evidenceId: string; snippet: string } | null; target?: { evidenceId: string; snippet: string } | null;
}

export interface BranchBudget { maxModelRequests: number; maxToolCalls: number; exemption: number; }

export interface BranchStats { requests: number; toolCalls: number; inputTokens: number; outputTokens: number; }

export interface BranchOutcome {
  branchId: string; tag: string;
  kind: "done" | "degraded" | "skipped";
  summary?: Record<string, unknown>;   // done：submitBranchSummary 的合法小结
  degraded?: { endReason: string; evidenceIds: string[]; lastTextTail?: string };
  skippedReason?: string;              // skipped：pool_exhausted | deadline_low
  files?: string[];
  stats: BranchStats;
}

type Trace = (event: string, fields: Record<string, unknown>) => void;
type ToolCaller = (name: string, callId: string, args: unknown, signal?: AbortSignal, timeoutMs?: number) => Promise<unknown>;

function toUserMessage(text: string): AgentMessage {
  return { role: "user", content: [{ type: "text", text }], timestamp: Date.now() };
}

function hasToolCalls(message: { content?: unknown[] } | undefined): boolean {
  return Boolean(message?.content?.some((block) => (block as { type?: string })?.type === "toolCall"));
}

function rejectionReason(message: string): string {
  const match = message.match(/Java 工具请求失败（HTTP (\d+)）：(.+)/);
  return match ? match[2] : message;
}

function references(value: unknown): string[] {
  const ids: string[] = [];
  const visit = (node: unknown) => {
    if (!node || typeof node !== "object") return;
    for (const [key, field] of Object.entries(node)) {
      if (key === "evidenceId" && typeof field === "string") ids.push(field);
      else if (typeof field === "object") visit(field);
    }
  };
  visit(value);
  return ids;
}

/** 单个分支 Agent：四个只读取证工具 + submitBranchSummary（branchId 由包装层注入）。 */
async function runBranchAgent(
  start: { reviewId: string; port: number; deadlineEpochMs: number; strategy?: string; contextMode?: string },
  point: ChangePointInput,
  budget: BranchBudget,
  options: { callTool?: ToolCaller; trace?: Trace; streamFn?: StreamFn },
): Promise<BranchOutcome> {
  const strategy = reviewStrategy(start.strategy);
  const trace = options.trace ?? (() => {});
  const { model, models } = createQwen();
  const callTool: ToolCaller = options.callTool ?? ((name, callId, args, signal, timeoutMs) =>
    // 真实入口由 full-review 传入；此处仅兜底，正常不会被用到。
    { throw new Error("Java 工具不可用"); });
  const baseRequests = budget.maxModelRequests;
  const baseTools = budget.maxToolCalls;
  const exemptionAvailable = budget.exemption;
  let branchAccepted = false;
  let branchReason = "";
  let exemptionUsed = false;
  let requests = 0;
  let toolCalls = 0;
  let inputTokens = 0;
  let outputTokens = 0;
  let lastTextTail: string | undefined;
  const controller: ControllerState = createControllerState();
  const limits: ControllerLimits = {
    maxModelRequests: baseRequests, maxToolCalls: baseTools,
    deadlineEpochMs: start.deadlineEpochMs, startedAtMs: Date.now(),
  };
  const evidenceIds = new Set<string>();
  let acceptedSummary: Record<string, unknown> | undefined;
  const pendingToolArgs = new Map<string, unknown>();

  const tools: AgentTool[] = branchToolsForStrategy(strategy.version).map(({ name, description, properties, required }) => ({
    name, label: name, description,
    parameters: { type: "object", properties, required, additionalProperties: false },
    execute: async (callId, args, signal) => {
      try {
        const remaining = Math.max(1, start.deadlineEpochMs - Date.now());
        const finalArgs = name === "submitBranchSummary" ? { ...(args as object), branchId: point.branchId } : args;
        const result = await callTool(name, callId, finalArgs, signal, Math.min(4_000, remaining));
        if (name === "submitBranchSummary") {
          if ((result as { accepted?: boolean })?.accepted === true) {
            branchAccepted = true;
            acceptedSummary = args as Record<string, unknown>;
            controller.lastSubmitRejection = null;
          } else {
            controller.lastSubmitRejection = (result as { reason?: string; message?: string })?.reason
              ?? (result as { message?: string })?.message ?? "Java 未接受分支小结";
          }
        }
        for (const id of references(result)) evidenceIds.add(id);
        trace("tool_result", { branchId: point.branchId, name, callId, evidenceIds: references(result),
          ...(name === "submitBranchSummary" ? { result } : {}) });
        return { content: [{ type: "text", text: JSON.stringify(result) }], details: undefined };
      } catch (error) {
        const message = error instanceof Error ? error.message : "JAVA_TOOL_ERROR";
        if (name === "submitBranchSummary") controller.lastSubmitRejection = rejectionReason(message);
        trace("tool_error", { branchId: point.branchId, name, callId, message });
        throw new Error(message.startsWith("Java 工具") ? message : "JAVA_TOOL_ERROR");
      }
    },
  }));

  const agent = new Agent({
    initialState: { model, tools, systemPrompt: strategy.prompt + branchPromptSuffix },
    toolExecution: "sequential",
    beforeToolCall: async ({ toolCall }) => {
      const isSubmit = toolCall.name === "submitBranchSummary";
      const toolExempt = isSubmit && exemptionUsed && exemptionAvailable > 0 && !branchAccepted;
      const blocked = branchAccepted ? "BRANCH_CLOSED"
        : branchReason || (toolCalls >= baseTools && !toolExempt ? "TOOL_BUDGET" : "");
      if (blocked) {
        if (!branchAccepted && !branchReason) branchReason = blocked;
        trace("tool_blocked", { branchId: point.branchId, reason: blocked });
        return { block: true, reason: blocked, terminate: true };
      }
      return undefined;
    },
    finishTurn: (turn) => {
      if (branchAccepted || branchReason) return { action: "end" };
      if (requests >= baseRequests) {
        // 基础请求预算耗尽：启用豁免轮（仅当池还允许且本次尚未豁免）
        if (exemptionUsed || exemptionAvailable === 0) {
          branchReason = branchReason || "MODEL_BUDGET";
          return { action: "end" };
        }
        exemptionUsed = true;
        if (hasToolCalls(turn.message)) {
          agent.steer(toUserMessage(branchLastChanceSteerMessage()));
          trace("branch_exemption", { branchId: point.branchId, via: "steer" });
        } else {
          const msg = controller.lastSubmitRejection
            ? branchRejectedFollowUpMessage(controller.lastSubmitRejection) : branchMissingFollowUpMessage();
          agent.followUp(toUserMessage(msg));
          trace("branch_exemption", { branchId: point.branchId, via: "followUp" });
        }
        return undefined;
      }
      // 正常轮次：探索中 steering / 收敛中 followUp
      if (hasToolCalls(turn.message)) {
        const signal = steeringDecision(controller, limits, Date.now(), requests, toolCalls, { deadlineWarning: false });
        if (signal) {
          agent.steer(toUserMessage(signal.message));
          markSteeringSent(controller, signal);
          trace("steering_queued", { branchId: point.branchId, kind: signal.kind, key: signal.key });
        }
      } else if (!controller.followUpSent) {
        controller.followUpSent = true;
        const msg = controller.lastSubmitRejection
          ? branchRejectedFollowUpMessage(controller.lastSubmitRejection) : branchMissingFollowUpMessage();
        agent.followUp(toUserMessage(msg));
        trace("followup_queued", { branchId: point.branchId, kind: controller.lastSubmitRejection ? "rejected" : "missing" });
      }
      return undefined;
    },
    streamFn: (currentModel, context, sdkOptions) => {
      trace("model_request", { branchId: point.branchId, request: ++requests });
      const remaining = Math.max(1, start.deadlineEpochMs - Date.now());
      const timeout = AbortSignal.timeout(Math.min(45_000, remaining));
      const signal = sdkOptions?.signal ? AbortSignal.any([sdkOptions.signal, timeout]) : timeout;
      const streamOptions = { ...sdkOptions, signal, maxRetries: 0, temperature: 0, maxTokens: 2_048 };
      return options.streamFn
        ? options.streamFn(currentModel, context, streamOptions)
        : models.streamSimple(currentModel, context, { ...streamOptions,
          onPayload: (payload) => ({ ...(payload as object), enable_thinking: false }) });
    },
  });

  agent.subscribe((event) => {
    if (event.type === "tool_execution_start") {
      toolCalls++;
      pendingToolArgs.set(event.toolCallId, event.args);
      trace("tool_start", { branchId: point.branchId, name: event.toolName, callId: event.toolCallId,
        argsSummary: JSON.stringify(event.args).slice(0, 2_000) });
    } else if (event.type === "tool_execution_end") {
      const args = pendingToolArgs.get(event.toolCallId);
      pendingToolArgs.delete(event.toolCallId);
      if (!event.isError) recordReadKey(controller, event.toolName, args);
      trace("tool_end", { branchId: point.branchId, name: event.toolName, callId: event.toolCallId,
        isError: event.isError, elapsedMillis: event.durationMs });
    } else if (event.type === "message_end" && event.message.role === "assistant") {
      const usage = event.message.usage;
      inputTokens += usage.input; outputTokens += usage.output;
      const texts = ((event.message.content ?? []) as { type?: string; text?: string }[])
        .filter((c) => c.type === "text" && typeof c.text === "string")
        .map((c) => c.text as string);
      if (texts.length) lastTextTail = texts.join(" ").slice(-500);
    }
  });

  const timer = setTimeout(() => { branchReason = branchReason || "TASK_DEADLINE"; agent.abort(); },
    Math.max(1, start.deadlineEpochMs - Date.now()));
  try {
    await agent.prompt(branchUserMessage(point));
  } catch {
    branchReason = branchReason || "AGENT_RUNTIME_ERROR";
  } finally {
    clearTimeout(timer);
  }

  const stats: BranchStats = { requests, toolCalls, inputTokens, outputTokens };
  const tag = `${point.type} ${point.files && point.files.length > 1 ? point.files.join(",") : point.path}`;
  if (branchAccepted) {
    return { branchId: point.branchId, tag, kind: "done", summary: acceptedSummary, stats };
  }
  return {
    branchId: point.branchId, tag, kind: "degraded",
    degraded: { endReason: branchReason || "MISSING_SUMMARY", evidenceIds: [...evidenceIds], lastTextTail },
    stats,
  };
}

export interface BranchSummaryInput {
  branchId: string; tag: string; status: "done" | "incomplete" | "skipped";
  goal?: string; conclusion?: string; evidenceIds?: string[]; testsFound?: string[];
  uncertainties?: string; endReason?: string; lastTextTail?: string; skippedReason?: string; files?: string[];
}

/** 顺序调度所有分支：预算池 + 剩余时间 + 降级摘要 + skipped 清单。 */
export async function runBranches(
  start: { reviewId: string; port: number; deadlineEpochMs: number; maxModelRequests: number; maxToolCalls: number; strategy?: string },
  changePoints: ChangePointInput[],
  options: { callTool?: ToolCaller; trace?: Trace; streamFn?: StreamFn },
): Promise<{ summaries: BranchSummaryInput[]; poolUsed: BranchStats; total: BranchStats }> {
  const trace = options.trace ?? (() => {});
  const poolRequests = Math.max(0, start.maxModelRequests - 6);   // 主线保底 6
  const poolTools = Math.max(0, start.maxToolCalls - 8);          // 主线保底 8
  let remainingRequests = poolRequests;
  let remainingTools = poolTools;
  const summaries: BranchSummaryInput[] = [];
  const total: BranchStats = { requests: 0, toolCalls: 0, inputTokens: 0, outputTokens: 0 };

  for (const point of changePoints) {
    const remainingMs = start.deadlineEpochMs - Date.now();
    if (remainingMs < 75_000) {
      for (const p of changePoints.slice(changePoints.indexOf(point))) {
        summaries.push({ branchId: p.branchId, tag: p.path, status: "skipped", skippedReason: "deadline_low", files: p.files });
        trace("branch_skipped", { branchId: p.branchId, reason: "deadline_low" });
      }
      break;
    }
    if (remainingRequests < 2 || remainingTools < 2) {
      for (const p of changePoints.slice(changePoints.indexOf(point))) {
        summaries.push({ branchId: p.branchId, tag: p.path, status: "skipped", skippedReason: "pool_exhausted", files: p.files });
        trace("branch_skipped", { branchId: p.branchId, reason: "pool_exhausted" });
      }
      break;
    }
    const base = Math.min(4, remainingRequests);
    const exemption = remainingRequests >= base + 1 ? 1 : 0;
    const budget: BranchBudget = { maxModelRequests: base, maxToolCalls: Math.min(7, remainingTools), exemption };
    trace("branch_start", { branchId: point.branchId, budget });
    const outcome = await runBranchAgent(start, point, budget, options);
    total.requests += outcome.stats.requests;
    total.toolCalls += outcome.stats.toolCalls;
    total.inputTokens += outcome.stats.inputTokens;
    total.outputTokens += outcome.stats.outputTokens;
    remainingRequests -= outcome.stats.requests;
    remainingTools -= outcome.stats.toolCalls;
    if (outcome.kind === "done") {
      const s = outcome.summary ?? {};
      summaries.push({ branchId: outcome.branchId, tag: outcome.tag, status: "done",
        goal: s.goal as string, conclusion: s.conclusion as string,
        evidenceIds: (s.evidenceIds as string[]) ?? [], testsFound: (s.testsFound as string[]) ?? [],
        uncertainties: s.uncertainties as string });
    } else if (outcome.kind === "degraded") {
      summaries.push({ branchId: outcome.branchId, tag: outcome.tag, status: "incomplete",
        endReason: outcome.degraded?.endReason, evidenceIds: outcome.degraded?.evidenceIds,
        lastTextTail: outcome.degraded?.lastTextTail });
    }
    trace("branch_end", { branchId: point.branchId, kind: outcome.kind, stats: outcome.stats });
  }
  return { summaries, poolUsed: { requests: poolRequests - remainingRequests, toolCalls: poolTools - remainingTools, inputTokens: 0, outputTokens: 0 }, total };
}
