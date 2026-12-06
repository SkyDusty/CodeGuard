import assert from "node:assert/strict";
import test from "node:test";
import { createServer } from "node:http";
import { randomUUID } from "node:crypto";
import { createAssistantMessageEventStream } from "@earendil-works/pi-ai";
import { runFullReview } from "../dist/full-review.js";
import { requestReviewTool } from "../dist/java-tool.js";
import { createHash } from "node:crypto";

const inspect = { type: "toolCall", id: "inspect", name: "inspectCode",
  arguments: { side: "TARGET", path: "src/main/java/example/DiscountPolicy.java", startLine: 4 } };
const submit = { type: "toolCall", id: "submit", name: "submitReview",
  arguments: { summary: "unit-only", findings: [], coverageNote: "unit-only" } };

function start(overrides = {}) {
  return { reviewId: randomUUID(), port: 8080, baseCommit: "a".repeat(40), targetCommit: "b".repeat(40),
    initialSummary: { totalHunks: 1 }, deadlineEpochMs: Date.now() + 10_000,
    maxModelRequests: 8, maxToolCalls: 12, ...overrides };
}

function message(content, stopReason = "toolUse") {
  return { role: "assistant", content, api: "openai-completions", provider: "test", model: "controlled-test",
    stopReason, timestamp: Date.now(), usage: { input: 4, output: 2, cacheRead: 0, cacheWrite: 0,
      totalTokens: 6, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } } };
}

function controlled(turns) {
  let next = 0;
  return () => {
    assert.ok(next < turns.length, "unexpected extra model request");
    const output = message(turns[next].content, turns[next++].reason ?? "toolUse");
    const stream = createAssistantMessageEventStream();
    queueMicrotask(() => { stream.push({ type: "start", partial: output });
      stream.push({ type: "done", reason: output.stopReason, message: output }); });
    return stream;
  };
}

test("合法提交使用 Pi finishTurn 结束，同轮后续业务调用被阻止，并记录用量", async () => {
  const calls = [];
  const events = [];
  const result = await runFullReview(start(), {
    streamFn: controlled([{ content: [inspect] }, { content: [submit, { ...inspect, id: "late" }] }]),
    callTool: async (name) => { calls.push(name); return name === "submitReview" ? { accepted: true } : { evidenceId: randomUUID() }; },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(result.requests, 2);
  assert.equal(result.inputTokens, 8);
  assert.equal(result.outputTokens, 4);
  assert.deepEqual(calls, ["inspectCode", "submitReview"]);
  assert.ok(events.some(e => e.event === "tool_blocked" && e.reason === "REVIEW_CLOSED"));
});

test("非法报告可在预算内修正", async () => {
  let attempts = 0;
  const result = await runFullReview(start(), {
    streamFn: controlled([{ content: [submit] }, { content: [{ ...submit, id: "corrected" }] }]),
    callTool: async () => { if (++attempts === 1) throw new Error("Java 工具请求失败（HTTP 400）：证据不存在"); return { accepted: true }; },
    trace: () => {},
  });
  assert.equal(result.success, true);
  assert.equal(attempts, 2);
});

test("模型提前结束只补提示一次，最终明确失败", async () => {
  const result = await runFullReview(start(), {
    streamFn: controlled([{ content: [{ type: "text", text: "done" }], reason: "stop" },
      { content: [{ type: "text", text: "still done" }], reason: "stop" }]),
    callTool: async () => assert.fail("should not call tool"), trace: () => {},
  });
  assert.equal(result.success, false);
  assert.equal(result.reason, "MISSING_SUBMISSION");
  assert.equal(result.requests, 2);
});

test("工具预算耗尽后不再执行工具或请求模型", async () => {
  let calls = 0;
  const result = await runFullReview(start({ maxToolCalls: 1 }), {
    streamFn: controlled([{ content: [inspect] }, { content: [{ ...inspect, id: "over-budget" }] }]),
    callTool: async () => { calls++; return {}; }, trace: () => {},
  });
  assert.equal(result.success, false);
  assert.equal(result.reason, "TOOL_BUDGET");
  assert.equal(calls, 1);
  assert.equal(result.requests, 2);
});

test("模型预算耗尽后使用原生结束钩子终止", async () => {
  const result = await runFullReview(start({ maxModelRequests: 1 }), {
    streamFn: controlled([{ content: [inspect] }]), callTool: async () => ({}), trace: () => {},
  });
  assert.equal(result.success, false);
  assert.equal(result.reason, "MODEL_BUDGET");
  assert.equal(result.requests, 1);
});

test("未知工具也计入工具尝试预算，不能绕过 beforeToolCall 校验阶段", async () => {
  const result = await runFullReview(start({ maxToolCalls: 1 }), {
    streamFn: controlled([{ content: [{ type: "toolCall", id: "unknown1", name: "unknown", arguments: {} },
      { type: "toolCall", id: "unknown2", name: "unknown", arguments: {} }] }]),
    callTool: async () => assert.fail("unknown tools cannot execute"), trace: () => {},
  });
  assert.equal(result.reason, "TOOL_BUDGET");
  assert.equal(result.requests, 1);
});

test("真实 HTTP 回调超时产生明确失败，不伪造工具成功", async () => {
  const server = createServer(() => {});
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const result = await runFullReview(start(), {
      streamFn: controlled([{ content: [inspect] }]),
      callTool: (name, callId, args, signal) => requestReviewTool(server.address().port, randomUUID(),
        randomUUID(), name, callId, args, signal, 30), trace: () => {},
    });
    assert.equal(result.success, false);
    assert.equal(result.reason, "TOOL_TIMEOUT_OR_UNAVAILABLE");
    assert.equal(result.requests, 1);
  } finally {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
});

test("验证回调等待覆盖 Docker Runner 全生命周期，同时受总体截止时间限制", async () => {
  let timeout;
  const verification = { type: "toolCall", id: "verify", name: "runVerification", arguments: {
    testIds: ["example.DiscountPolicyTest"], hypothesis: "unit lifecycle budget", evidenceIds: [randomUUID()] } };
  const result = await runFullReview(start({ deadlineEpochMs: Date.now() + 240_000 }), {
    streamFn: controlled([{ content: [verification] }, { content: [submit] }]),
    callTool: async (name, _callId, _args, _signal, timeoutMs) => {
      if (name === "runVerification") { timeout = timeoutMs; return { status: "TIMEOUT" }; }
      return { accepted: true };
    }, trace: () => {},
  });
  assert.equal(result.success, true);
  assert.equal(timeout, 200_000);
});

test("总体截止时间取消正在等待的模型", async () => {
  const result = await runFullReview(start({ deadlineEpochMs: Date.now() + 100 }), {
    streamFn: (_model, _context, options) => {
      const stream = createAssistantMessageEventStream();
      const abort = () => stream.push({ type: "error", reason: "aborted", error: message([], "aborted") });
      if (options.signal.aborted) abort(); else options.signal.addEventListener("abort", abort, { once: true });
      return stream;
    }, callTool: async () => ({}), trace: () => {},
  });
  assert.equal(result.success, false);
  assert.equal(result.reason, "TASK_DEADLINE");
});

test("服务端策略选择真实提示和 schema，Trace 哈希对应实际模型输入", async () => {
  const events = [];
  const run = controlled([{ content: [submit] }]);
  let prompt;
  const result = await runFullReview(start({ strategy: "contract-v1" }), {
    streamFn: (model, context, options) => {
      const system = context.messages.find(m => m.role === "system");
      prompt = system.content;
      const schema = system.toolsAdded.find(t => t.name === "submitReview").parameters;
      assert.ok(schema.properties.findings.items.required.includes("rationale"));
      return run(model, context, options);
    },
    callTool: async () => ({ accepted: true }), trace: (event, fields) => events.push({event,...fields}),
  });
  assert.equal(result.success, true);
  assert.match(prompt, /调用方/);
  const event = events.find(e => e.event === "review_start");
  assert.equal(event.promptVersion, "contract-v1");
  assert.equal(event.promptSha256, createHash("sha256").update(prompt).digest("hex"));
  await assert.rejects(() => runFullReview(start({strategy:"arbitrary-path"})), /STRATEGY/);
});

// —— steering / followUp 控制器端到端 ——

const search = { type: "toolCall", id: "search", name: "searchEvidence",
  arguments: { scope: "SOURCE", query: "DiscountPolicy" } };
const inspectA = { type: "toolCall", id: "inspectA", name: "inspectCode",
  arguments: { side: "TARGET", path: "src/main/java/example/DiscountPolicy.java", startLine: 1 } };

test("交替重复只读查询触发 steering 纠偏并注入模型上下文", async () => {
  const events = [];
  const userTexts = [];
  const run = controlled([{ content: [inspectA] }, { content: [search] }, { content: [{ ...inspectA, id: "inspectA2" }] },
    { content: [submit] }]);
  const result = await runFullReview(start(), {
    streamFn: (model, context, options) => {
      const last = context.messages.filter(m => m.role === "user").at(-1);
      if (last) userTexts.push(last.content.map(c => c.text).join(""));
      return run(model, context, options);
    },
    callTool: async (name) => name === "submitReview" ? { accepted: true } : { evidenceId: randomUUID() },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(result.requests, 4);
  const steering = events.find(e => e.event === "steering_queued");
  assert.ok(steering, "应触发 steering");
  assert.equal(steering.kind, "duplicate");
  assert.ok(userTexts.some(t => t.includes("停止重复")), "纠偏指令应注入后续模型请求");
});

test("软预算预警在 60% 请求数触发，且继续可正常提交", async () => {
  const events = [];
  const distinct = i => ({ type: "toolCall", id: `inspect${i}`, name: "inspectCode",
    arguments: { side: "TARGET", path: `src/main/java/example/P${i}.java`, startLine: 1 } });
  const result = await runFullReview(start({ maxModelRequests: 8 }), {
    streamFn: controlled([1, 2, 3, 4, 5].map(i => ({ content: [distinct(i)] })).concat({ content: [submit] })),
    callTool: async (name) => name === "submitReview" ? { accepted: true } : { evidenceId: randomUUID() },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(result.requests, 6);
  const budget = events.find(e => e.event === "steering_queued" && e.kind === "softBudget");
  assert.ok(budget, "请求数达到 60% 应触发软预算预警");
});

test("模型收敛未提交由 followUp 拉起补交", async () => {
  const events = [];
  const result = await runFullReview(start(), {
    streamFn: controlled([{ content: [{ type: "text", text: "done" }], reason: "stop" }, { content: [submit] }]),
    callTool: async () => ({ accepted: true }), trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(result.requests, 2);
  const fu = events.find(e => e.event === "followup_queued");
  assert.ok(fu, "收敛后应触发 followUp");
  assert.equal(fu.kind, "missing");
});

test("提交被拒后放弃，followUp 转达拒绝原因并补交成功", async () => {
  const events = [];
  let attempts = 0;
  const result = await runFullReview(start(), {
    streamFn: controlled([{ content: [submit] }, { content: [{ type: "text", text: "give up" }], reason: "stop" },
      { content: [{ ...submit, id: "resubmit" }] }]),
    callTool: async () => {
      if (++attempts === 1) throw new Error("Java 工具请求失败（HTTP 400）：证据不存在");
      return { accepted: true };
    }, trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(result.requests, 3);
  const fu = events.find(e => e.event === "followup_queued");
  assert.ok(fu, "被拒后放弃应触发 followUp");
  assert.equal(fu.kind, "rejected");
});
