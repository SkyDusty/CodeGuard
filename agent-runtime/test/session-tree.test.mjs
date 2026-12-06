import assert from "node:assert/strict";
import test from "node:test";
import { randomUUID } from "node:crypto";
import { createAssistantMessageEventStream } from "@earendil-works/pi-ai";
import { runBranchedReview } from "../dist/full-review.js";

const inspect = (id, path) => ({ type: "toolCall", id, name: "inspectCode",
  arguments: { side: "TARGET", path, startLine: 1 } });
const branchSubmit = (id, conclusion = "结论") => ({ type: "toolCall", id, name: "submitBranchSummary",
  arguments: { goal: "目标", conclusion, evidenceIds: ["e1"], testsFound: [], uncertainties: "无" } });
const submit = { type: "toolCall", id: "submit", name: "submitReview",
  arguments: { summary: "s", findings: [], coverageNote: "c" } };

function start(overrides = {}) {
  return { reviewId: randomUUID(), port: 8080, baseCommit: "a".repeat(40), targetCommit: "b".repeat(40),
    initialSummary: { totalHunks: 1 }, deadlineEpochMs: Date.now() + 240_000,
    maxModelRequests: 16, maxToolCalls: 24, ...overrides };
}

function message(content, stopReason = "toolUse") {
  return { role: "assistant", content, api: "openai-completions", provider: "test", model: "controlled-test",
    stopReason, timestamp: Date.now(), usage: { input: 4, output: 2, cacheRead: 0, cacheWrite: 0,
      totalTokens: 6, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } } };
}

function controlled(turns) {
  let next = 0;
  return () => {
    if (next >= turns.length) throw new Error("unexpected extra model request #" + (next + 1));
    const output = message(turns[next].content, turns[next++].reason ?? "toolUse");
    const stream = createAssistantMessageEventStream();
    queueMicrotask(() => { stream.push({ type: "start", partial: output });
      stream.push({ type: "done", reason: output.stopReason, message: output }); });
    return stream;
  };
}

const cp1 = { branchId: "branch-1", type: "MODIFY", path: "A.java", files: ["A.java"],
  targetRanges: [{ startLine: 4, endLine: 4 }], base: { evidenceId: "e-base", snippet: "a" },
  target: { evidenceId: "e-tgt", snippet: "b" } };
const cp2 = { branchId: "branch-2", type: "MODIFY", path: "B.java", files: ["B.java"],
  targetRanges: [{ startLine: 5, endLine: 5 }], base: { evidenceId: "e-base2", snippet: "c" },
  target: { evidenceId: "e-tgt2", snippet: "d" } };

test("会话树：单改动点短路走单线，不产生分支", async () => {
  const events = [];
  const result = await runBranchedReview(start({ sessionTree: true, changePoints: [cp1] }), {
    streamFn: controlled([{ content: [submit] }]),
    callTool: async (name) => name === "submitReview" ? { accepted: true } : { evidenceId: randomUUID() },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(events.some(e => e.event === "branch_start"), false);
});

test("会话树：两个分支顺序执行并回流主线，主线提交成功", async () => {
  const events = [];
  const calls = [];
  const userTexts = [];
  const run = controlled([
    { content: [inspect("i1", "A.java")] }, { content: [branchSubmit("bs1", "A 结论")] },
    { content: [inspect("i2", "B.java")] }, { content: [branchSubmit("bs2", "B 结论")] },
    { content: [submit] },
  ]);
  const result = await runBranchedReview(start({ sessionTree: true, changePoints: [cp1, cp2] }), {
    streamFn: (model, context, options) => {
      const last = context.messages.filter(m => m.role === "user").at(-1);
      if (last) userTexts.push(last.content.map(c => c.text).join(""));
      return run(model, context, options);
    },
    callTool: async (name, _callId, args) => {
      calls.push({ name, args });
      if (name === "submitBranchSummary") return { accepted: true };
      if (name === "submitReview") return { accepted: true };
      return { evidenceId: randomUUID() };
    },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.equal(events.filter(e => e.event === "branch_start").length, 2);
  assert.equal(events.filter(e => e.event === "branch_end" && e.kind === "done").length, 2);
  // branchId 由 Node 包装层注入，模型入参里没有
  const bs = calls.find(c => c.name === "submitBranchSummary");
  assert.equal(bs.args.branchId, "branch-1");
  assert.equal(bs.args.goal, "目标");
  // 主线上下文包含分支小结
  assert.ok(userTexts.some(t => t.includes("各分支调查小结") && t.includes("A 结论") && t.includes("B 结论")));
});

test("会话树：分支耗尽预算降级、剩余改动点 skipped，主线仍收到清单", async () => {
  const events = [];
  const userTexts = [];
  // 分支池 = maxModelRequests - 6 = 2：branch-1 得 2 请求且无豁免，随后 branch-2 skipped。
  const run = controlled([
    { content: [inspect("i1", "A.java")] },
    { content: [{ type: "text", text: "放弃" }], reason: "stop" },
    { content: [submit] },
  ]);
  const result = await runBranchedReview(start({ sessionTree: true, changePoints: [cp1, cp2], maxModelRequests: 8 }), {
    streamFn: (model, context, options) => {
      const last = context.messages.filter(m => m.role === "user").at(-1);
      if (last) userTexts.push(last.content.map(c => c.text).join(""));
      return run(model, context, options);
    },
    callTool: async (name) => name === "submitReview" ? { accepted: true } : { evidenceId: randomUUID() },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  assert.ok(events.some(e => e.event === "branch_end" && e.kind === "degraded"));
  assert.ok(events.some(e => e.event === "branch_skipped" && e.reason === "pool_exhausted"));
  assert.ok(userTexts.some(t => t.includes("尚未调查") && t.includes("branch-2")));
});

test("会话树：主线请求/工具预算按分支已用扣减（含回流），deadline 沿用全局绝对截止", async () => {
  const events = [];
  // 两分支各 2 请求/2 工具，合计 4/4；主线 review_start 应显示 16-4=12 请求、24-4=20 工具。
  const run = controlled([
    { content: [inspect("i1", "A.java")] }, { content: [branchSubmit("bs1")] },
    { content: [inspect("i2", "B.java")] }, { content: [branchSubmit("bs2")] },
    { content: [submit] },
  ]);
  const result = await runBranchedReview(start({ sessionTree: true, changePoints: [cp1, cp2] }), {
    streamFn: run,
    callTool: async (name) => name === "submitReview" || name === "submitBranchSummary"
      ? { accepted: true } : { evidenceId: randomUUID() },
    trace: (event, fields) => events.push({ event, ...fields }),
  });
  assert.equal(result.success, true);
  const reviewStart = events.find(e => e.event === "review_start");
  assert.ok(reviewStart, "主线应发出 review_start");
  assert.equal(reviewStart.maxModelRequests, 12);
  assert.equal(reviewStart.maxToolCalls, 20);
});
