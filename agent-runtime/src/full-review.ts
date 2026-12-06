import { Agent, type AgentTool, type AgentMessage, type StreamFn } from "@earendil-works/pi-agent-core";
import { requestReviewTool } from "./java-tool.js";
import { createQwen } from "./qwen.js";
import { toolsForStrategy } from "./review-tools.js";
import { reviewStrategy, reviewQuestion } from "./review-prompt.js";
import { createHash } from "node:crypto";
import {
  createControllerState, followUpDecision, markSteeringSent, recordReadKey, steeringDecision,
  type ControllerLimits, type ControllerState,
} from "./review-controller.js";
import { runBranches, type ChangePointInput, type BranchSummaryInput } from "./session-tree.js";

export interface ReviewStart {
  reviewId: string;
  port: number;
  baseCommit: string;
  targetCommit: string;
  initialSummary: unknown;
  deadlineEpochMs: number;
  maxModelRequests: number;
  maxToolCalls: number;
  contextMode?: string;
  strategy?: string;
  changePoints?: ChangePointInput[];
  sessionTree?: boolean;
  branchSummaries?: BranchSummaryInput[];
}

type Trace = (event: string, fields: Record<string, unknown>) => void;
type ToolCaller = (name: string, callId: string, args: unknown, signal?: AbortSignal, timeoutMs?: number) => Promise<unknown>;

export function validateStart(start: ReviewStart) {
  reviewStrategy(start?.strategy);
  if (!start || !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(start.reviewId)
      || !Number.isInteger(start.port) || start.port < 1 || start.port > 65535
      || !/^[0-9a-f]{40}$/.test(start.baseCommit) || !/^[0-9a-f]{40}$/.test(start.targetCommit)
      || !Number.isSafeInteger(start.deadlineEpochMs)
      || !Number.isInteger(start.maxModelRequests) || start.maxModelRequests < 1 || start.maxModelRequests > 32
      || !Number.isInteger(start.maxToolCalls) || start.maxToolCalls < 1 || start.maxToolCalls > 64) {
    throw new Error("INVALID_START_CONTEXT");
  }
}

/** 从 Java 工具错误消息里剥离可读的拒绝原因。 */
function rejectionReason(message: string): string {
  const match = message.match(/Java 工具请求失败（HTTP (\d+)）：(.+)/);
  return match ? match[2] : message;
}

function toUserMessage(text: string): AgentMessage {
  return { role: "user", content: [{ type: "text", text }], timestamp: Date.now() };
}

/** 测试可注入受控模型；正式入口始终使用已验证的百炼 Provider 和真实 Java 回调。 */
export async function runFullReview(start: ReviewStart, options: {
  streamFn?: StreamFn; callTool?: ToolCaller; trace?: Trace;
} = {}) {
  validateStart(start);
  const strategy = reviewStrategy(start.strategy);
  const trace = options.trace ?? ((event, fields) => console.log(JSON.stringify({ ts: new Date().toISOString(), event, ...fields })));
  const { model, models } = createQwen();
  const callTool: ToolCaller = options.callTool ?? ((name, callId, args, signal, timeoutMs) =>
    requestReviewTool(start.port, process.env.CODEGUARD_LOCAL_TOKEN!, start.reviewId, name, callId, args, signal, timeoutMs));
  const started = Date.now();
  let requests = 0;
  let toolCalls = 0;
  let accepted = false;
  let reason = "";
  let inputTokens = 0;
  let outputTokens = 0;
  let cacheReadTokens = 0;
  let cacheWriteTokens = 0;
  let usageAvailable = false;
  let payloadBytes = 0;
  let requestTimeoutReason = "MODEL_ERROR_OR_TIMEOUT";
  const controller: ControllerState = createControllerState();
  const limits: ControllerLimits = {
    maxModelRequests: start.maxModelRequests,
    maxToolCalls: start.maxToolCalls,
    deadlineEpochMs: start.deadlineEpochMs,
    startedAtMs: started,
  };
  const pendingToolArgs = new Map<string, unknown>();
  const tools: AgentTool[] = toolsForStrategy(strategy.version).map(({ name, description, properties, required }) => ({
    name, label: name, description,
    parameters: { type: "object", properties, required, additionalProperties: false },
    execute: async (callId, args, signal) => {
      try {
        const remaining = Math.max(1, start.deadlineEpochMs - Date.now());
        // 包含镜像检查、创建、120 秒执行、输出收集和清理；仍受任务截止时间约束。
        const timeout = Math.min(name === "runVerification" ? 200_000 : 4_000, remaining);
        const result = await callTool(name, callId, args, signal, timeout);
        if (name === "submitReview") {
          if ((result as { accepted?: boolean })?.accepted === true) {
            accepted = true;
            controller.lastSubmitRejection = null;
          } else {
            controller.lastSubmitRejection = (result as { reason?: string; message?: string })?.reason
              ?? (result as { message?: string })?.message ?? "Java 未接受提交";
          }
        }
        trace("tool_result", { name, callId, ...references(result),
          ...(name === "runVerification" || name === "submitReview" ? { result } : {}) });
        return { content: [{ type: "text", text: JSON.stringify(result) }], details: undefined };
      } catch (error) {
        const message = error instanceof Error ? error.message : "JAVA_TOOL_ERROR";
        if (name === "submitReview") {
          controller.lastSubmitRejection = rejectionReason(message);
        }
        if (message.startsWith("Java 工具服务不可用或请求超时")) { reason = "TOOL_TIMEOUT_OR_UNAVAILABLE"; }
        else if (/HTTP (401|403|404|409|500)/.test(message)) { reason = "JAVA_TOOL_REJECTED"; }
        // 400 校验失败由 Pi 作为错误工具结果回传，模型可以使用剩余预算修正。
        throw new Error(message.startsWith("Java 工具") ? message : "JAVA_TOOL_ERROR");
      }
    },
  }));
  const agent = new Agent({
    initialState: { model, tools, systemPrompt: strategy.prompt },
    toolExecution: "sequential",
    beforeToolCall: async () => {
      const blocked = accepted ? "REVIEW_CLOSED" : reason || (toolCalls > start.maxToolCalls ? "TOOL_BUDGET" : "");
      if (blocked) {
        if (!accepted) { reason = blocked; }
        trace("tool_blocked", { reason: blocked });
        return { block: true, reason: blocked, terminate: true };
      }
      return undefined;
    },
    // 软引导：steering / followUp 只在轮次边界入队，循环会因队列非空自动续跑。
    // finishTurn 只负责硬终止（已接受 / 硬失败 / 请求预算耗尽），永不返回 continue。
    finishTurn: (turn) => {
      if (accepted || reason) { return { action: "end" }; }
      if (requests >= start.maxModelRequests) { reason = "MODEL_BUDGET"; return { action: "end" }; }
      const hasToolCalls = (turn.message.content ?? []).some((block) => (block as { type?: string }).type === "toolCall");
      if (hasToolCalls) {
        // 模型仍在探索：只做软引导。
        const signal = steeringDecision(controller, limits, Date.now(), requests, toolCalls);
        if (signal) {
          agent.steer(toUserMessage(signal.message));
          markSteeringSent(controller, signal);
          trace("steering_queued", { kind: signal.kind, key: signal.key, message: signal.message.slice(0, 200) });
        }
      } else {
        // 模型准备收敛：只走交付门禁补漏。
        const signal = followUpDecision(controller, accepted, Boolean(reason));
        if (signal) {
          agent.followUp(toUserMessage(signal.message));
          controller.followUpSent = true;
          trace("followup_queued", { kind: signal.kind });
        }
      }
      return undefined;
    },
    streamFn: (currentModel, context, sdkOptions) => {
      trace("model_request", { request: ++requests });
      const remaining = Math.max(1, start.deadlineEpochMs - Date.now());
      requestTimeoutReason = remaining <= 45_000 ? "TASK_DEADLINE" : "MODEL_ERROR_OR_TIMEOUT";
      const timeout = AbortSignal.timeout(Math.min(45_000, remaining));
      const signal = sdkOptions?.signal ? AbortSignal.any([sdkOptions.signal, timeout]) : timeout;
      const streamOptions = { ...sdkOptions, signal, maxRetries: 0, temperature: 0, maxTokens: 2_048 };
      return options.streamFn ? options.streamFn(currentModel, context, streamOptions)
        : models.streamSimple(currentModel, context, { ...streamOptions,
          onPayload: payload => {
            const actual = { ...payload as object, enable_thinking: false };
            const bytes = Buffer.byteLength(JSON.stringify(actual));
            payloadBytes += bytes;
            trace("model_payload", { request: requests, bytes });
            return actual;
          },
          onResponse: ({ status }) => trace("model_http_response", { request: requests, httpStatus: status }),
        });
    },
  });
  agent.subscribe(event => {
    if (event.type === "tool_execution_start") {
      toolCalls++;
      pendingToolArgs.set(event.toolCallId, event.args);
      // 未知工具或 schema 错误会在 beforeToolCall 之前被 SDK 拒绝，也必须计入尝试预算。
      if (toolCalls > start.maxToolCalls && !accepted) { reason = "TOOL_BUDGET"; }
      trace("tool_start", { name: event.toolName, callId: event.toolCallId,
        argsSummary: JSON.stringify(event.args).slice(0, 2_000) });
    } else if (event.type === "tool_execution_end") {
      const args = pendingToolArgs.get(event.toolCallId);
      pendingToolArgs.delete(event.toolCallId);
      if (!event.isError) { recordReadKey(controller, event.toolName, args); }
      trace("tool_end", { name: event.toolName, callId: event.toolCallId, isError: event.isError, elapsedMillis: event.durationMs });
    } else if (event.type === "message_end" && event.message.role === "assistant") {
      const { usage, stopReason } = event.message;
      inputTokens += usage.input;
      outputTokens += usage.output;
      cacheReadTokens += usage.cacheRead;
      cacheWriteTokens += usage.cacheWrite;
      usageAvailable ||= usage.totalTokens > 0;
      trace("model_turn_end", { request: requests, stopReason, usage, responseModel: event.message.model });
      if (stopReason === "error" || stopReason === "aborted") {
        // 请求信号可能比总体定时器先一个时钟刻度触发，仍按该请求实际使用的时限归因。
        reason ||= stopReason === "aborted" ? requestTimeoutReason : "MODEL_ERROR_OR_TIMEOUT";
      }
    }
  });
  const timer = setTimeout(() => { reason = "TASK_DEADLINE"; agent.abort(); }, Math.max(1, start.deadlineEpochMs - Date.now()));
  trace("review_start", { reviewId: start.reviewId, model: model.id, promptVersion: strategy.version,
    promptSha256: createHash("sha256").update(strategy.prompt).digest("hex"),
    toolsSha256: createHash("sha256").update(JSON.stringify(tools.map(t => ({name:t.name,description:t.description,parameters:t.parameters})))).digest("hex"),
    contextMode: start.contextMode ?? "AST",
    baseCommit: start.baseCommit, targetCommit: start.targetCommit,
    maxModelRequests: start.maxModelRequests, maxToolCalls: start.maxToolCalls });
  try {
    // 收敛后由 followUp 队列在 finishTurn 内拉起补交，不再手写第二次 prompt。
    const initialText = reviewQuestion + JSON.stringify(start.initialSummary)
      + (start.branchSummaries?.length ? "\n\n各分支调查小结（含未调查清单，请优先核查未调查改动点）：\n"
        + renderBranchSummaries(start.branchSummaries) : "");
    await agent.prompt(initialText);
  } catch {
    reason ||= "AGENT_RUNTIME_ERROR";
  } finally {
    clearTimeout(timer);
  }
  const result = { success: accepted && !reason, reason: reason || (accepted ? "" : "MISSING_SUBMISSION"),
    accepted, requests, toolCalls, usageAvailable, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, payloadBytes,
    elapsedMillis: Date.now() - started };
  trace("runtime_end", result);
  return result;
}

function references(value: unknown) {
  const evidenceIds: string[] = [];
  const verificationIds: string[] = [];
  function visit(node: unknown) {
    if (!node || typeof node !== "object") { return; }
    for (const [key, field] of Object.entries(node)) {
      if (key === "evidenceId" && typeof field === "string") { evidenceIds.push(field); }
      else if (key === "verificationId" && typeof field === "string") { verificationIds.push(field); }
      else if (typeof field === "object") { visit(field); }
    }
  }
  visit(value);
  return { evidenceIds, verificationIds };
}

function renderBranchSummaries(summaries: BranchSummaryInput[]): string {
  return summaries.map((s) => {
    if (s.status === "done") {
      return `[${s.branchId} ${s.tag}] 结论：${s.conclusion ?? ""}\n证据：${(s.evidenceIds ?? []).join(", ") || "无"}\n发现的测试：${(s.testsFound ?? []).join(", ") || "无"}\n不确定：${s.uncertainties ?? ""}`;
    }
    if (s.status === "incomplete") {
      return `[${s.branchId} ${s.tag}] 分支调查未完成（${s.endReason ?? "未知原因"}）。已取得证据：${(s.evidenceIds ?? []).join(", ") || "无"}。片段：${s.lastTextTail ?? ""}`;
    }
    return `[${s.branchId} ${s.tag}] 尚未调查（${s.skippedReason ?? "skipped"}）。请主线优先核查此改动点。`;
  }).join("\n\n");
}

/** 会话树入口：开关开启且多改动点时，先跑分支、再跑主线（注入分支小结）。 */
export async function runBranchedReview(start: ReviewStart, options: {
  streamFn?: StreamFn; callTool?: ToolCaller; trace?: Trace;
} = {}) {
  if (!start.sessionTree || !start.changePoints || start.changePoints.length <= 1) {
    return runFullReview(start, options);
  }
  const callTool: ToolCaller = options.callTool ?? ((name, callId, args, signal, timeoutMs) =>
    requestReviewTool(start.port, process.env.CODEGUARD_LOCAL_TOKEN!, start.reviewId, name, callId, args, signal, timeoutMs));
  const { summaries, poolUsed, total } = await runBranches(
    { reviewId: start.reviewId, port: start.port, deadlineEpochMs: start.deadlineEpochMs,
      maxModelRequests: start.maxModelRequests, maxToolCalls: start.maxToolCalls, strategy: start.strategy },
    start.changePoints,
    { callTool, trace: options.trace, streamFn: options.streamFn },
  );
  options.trace?.("session_tree", { branchPoolUsed: poolUsed, branchTotal: total });
  // 主线预算 = 保底 6 + 分支池未用余额回流；总请求/工具严格 ≤ start 的全局预算。
  const mainBudget = {
    maxModelRequests: Math.max(1, start.maxModelRequests - total.requests),
    maxToolCalls: Math.max(1, start.maxToolCalls - total.toolCalls),
  };
  return runFullReview({ ...start, branchSummaries: summaries, ...mainBudget }, options);
}
