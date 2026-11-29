import { Agent, type AgentTool } from "@earendil-works/pi-agent-core";
import { callJavaTool } from "./java-tool.js";
import { createQwen } from "./qwen.js";

const TOOL_NAME = "getChangeSummary";

function trace(event: string, fields: Record<string, unknown>) {
  console.log(JSON.stringify({ ts: new Date().toISOString(), event, ...fields }));
}

async function runProbe() {
  const token = process.env.CODEGUARD_LOCAL_TOKEN;
  const port = Number(process.env.CODEGUARD_PORT ?? "8080");
  if (!token?.trim() || !process.env.DASHSCOPE_API_KEY?.trim()) {
    throw new Error("请设置 CODEGUARD_LOCAL_TOKEN 和 DASHSCOPE_API_KEY");
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("CODEGUARD_PORT 必须是有效的 TCP 端口");
  }
  const { model, models, endpoint } = createQwen();

  let receivedProbeCode: string | undefined;
  let toolFailure: string | undefined;
  const tool: AgentTool = {
    name: TOOL_NAME,
    label: "获取变更摘要",
    description: "读取 Java 审查服务刚生成的演示变更摘要，包含 probeCode 和 changedFiles。",
    parameters: { type: "object", properties: {}, additionalProperties: false },
    execute: async (callId, args, signal) => {
      try {
        const summary = await callJavaTool(port, token, TOOL_NAME, callId, args, signal);
        receivedProbeCode = summary.probeCode;
        trace("java_tool_response", { callId, httpStatus: 200, ...summary });
        // 工具结果交回 Pi，由 SDK 负责带原调用 ID 发起下一次模型请求。
        return { content: [{ type: "text", text: JSON.stringify(summary) }], details: summary };
      } catch (error) {
        toolFailure = error instanceof Error ? error.message : "Java 工具请求失败";
        throw new Error(toolFailure);
      }
    },
  };

  let requestCount = 0;
  const agent = new Agent({
    initialState: {
      model,
      tools: [tool],
      systemPrompt: "你是 CodeGuard M1 审查探针。只根据工具结果回答。",
    },
    toolExecution: "sequential",
    // Java 失败时保留 Pi 的工具错误事件，并在本轮结束，避免再等一次模型响应。
    finishTurn: () => toolFailure ? { action: "end" } : undefined,
    streamFn: (currentModel, context, options) => models.streamSimple(currentModel, context, {
      ...options,
      temperature: 0,
      maxTokens: 256,
      maxRetries: 0,
      timeoutMs: 45_000,
      onPayload: (payload) => {
        if (requestCount >= 4) {
          throw new Error("M1 模型请求预算已用完");
        }
        // Trace 只记录角色和调用 ID，避免写出完整请求、凭证或思考内容。
        const request = payload as {
          messages: { role: string; tool_call_id?: string }[];
        };
        trace("model_request", {
          request: ++requestCount,
          roles: request.messages.map(({ role }) => role),
          toolResultCallIds: request.messages.flatMap(({ tool_call_id }) => tool_call_id ?? []),
        });
        return { ...request, enable_thinking: false };
      },
      onResponse: ({ status }) => {
        trace("model_http_response", { request: requestCount, httpStatus: status });
      },
    }),
  });

  agent.subscribe((event) => {
    if (event.type === "tool_execution_start") {
      trace("pi_tool_start", { tool: event.toolName, callId: event.toolCallId });
    } else if (event.type === "tool_execution_end") {
      trace("pi_tool_end", { tool: event.toolName, callId: event.toolCallId, isError: event.isError });
    } else if (event.type === "message_end" && event.message.role === "assistant") {
      const { stopReason, usage } = event.message;
      trace("model_turn_end", { request: requestCount, stopReason, inputTokens: usage.input, outputTokens: usage.output });
    }
  });

  trace("probe_start", { reviewId: "m1-demo", model: model.id, providerHost: endpoint.hostname });
  await agent.prompt("请调用 getChangeSummary 一次。拿到工具结果后，最终回答只输出 probeCode 字段的值。");

  const last = agent.state.messages.at(-1);
  if (toolFailure) {
    throw new Error(toolFailure);
  }
  if (last?.role !== "assistant" || last.stopReason !== "stop") {
    // 百炼的错误正文可能包含敏感字段，仅提取 HTTP 状态用于排查。
    const status = last?.role === "assistant" ? /^(?:HTTP )?([45]\d\d)\b/.exec(last.errorMessage ?? "")?.[1] : undefined;
    throw new Error(status ? `百炼请求失败（HTTP ${status}）` : "百炼未返回完整答复，请检查端点和模型配置");
  }
  const answer = last.content.flatMap((part) => part.type === "text" ? part.text : []).join("").trim();
  if (!receivedProbeCode || answer !== receivedProbeCode) {
    throw new Error("模型最终回答与 Java 返回的 probeCode 不一致");
  }
  trace("probe_verified", { model: model.id, answer, requestCount });
}

runProbe().catch((error: unknown) => {
  trace("probe_failed", {
    message: error instanceof Error && /^(请设置|CODEGUARD_|DASHSCOPE_|Java 工具|百炼|模型最终)/.test(error.message)
      ? error.message
      : "M1 探针运行失败",
  });
  process.exitCode = 1;
});
