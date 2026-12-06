import assert from "node:assert/strict";
import test from "node:test";
import {
  createControllerState, normalizeReadKey, steeringDecision, followUpDecision,
  markSteeringSent, recordReadKey, softDeadlineWarningMs,
  missingFollowUpMessage,
} from "../dist/review-controller.js";

function limits(overrides = {}) {
  return { maxModelRequests: 8, maxToolCalls: 12, deadlineEpochMs: Date.now() + 240_000,
    startedAtMs: Date.now(), ...overrides };
}

test("normalizeReadKey：行号区间纳入 key，非只读工具返回 null", () => {
  const base = { side: "TARGET", path: "src/main/java/example/A.java", startLine: 1 };
  assert.notEqual(
    normalizeReadKey("inspectCode", { ...base, lineCount: 100 }),
    normalizeReadKey("inspectCode", { ...base, startLine: 101, lineCount: 100 }),
  );
  assert.equal(
    normalizeReadKey("inspectCode", { ...base, lineCount: 20 }),
    normalizeReadKey("inspectCode", { ...base, lineCount: 20 }),
  );
  assert.equal(normalizeReadKey("searchEvidence", { scope: "SOURCE", query: "foo", limit: 5 }),
    "searchEvidence:SOURCE:foo:5");
  assert.equal(normalizeReadKey("findReferences", { symbolId: "sym-1", limit: 3 }), "findReferences:sym-1:3");
  assert.equal(normalizeReadKey("getChangeSummary", { cursor: 0 }), "getChangeSummary:0");
  assert.equal(normalizeReadKey("getChangeSummary", {}), "getChangeSummary:first");
  assert.equal(normalizeReadKey("runVerification", { testIds: ["t"] }), null);
  assert.equal(normalizeReadKey("submitReview", { summary: "s" }), null);
  assert.equal(normalizeReadKey("unknown", {}), null);
});

test("steeringDecision：交替重复 A→B→A 命中，按 key 去重，总上限 2", () => {
  const state = createControllerState();
  const A = normalizeReadKey("inspectCode", { side: "TARGET", path: "A.java", startLine: 1 });
  const B = normalizeReadKey("searchEvidence", { scope: "SOURCE", query: "b" });
  recordReadKey(state, "inspectCode", { side: "TARGET", path: "A.java", startLine: 1 });
  recordReadKey(state, "searchEvidence", { scope: "SOURCE", query: "b" });
  recordReadKey(state, "inspectCode", { side: "TARGET", path: "A.java", startLine: 1 }); // A 第二次
  const sig = steeringDecision(state, limits(), Date.now(), 2, 3);
  assert.equal(sig.kind, "duplicate");
  assert.equal(sig.key, A);
  markSteeringSent(state, sig);
  // 同一 key 不再纠
  assert.equal(steeringDecision(state, limits(), Date.now(), 2, 3), null);
  // 不同 key（B 出现第二次）可再纠一次
  recordReadKey(state, "searchEvidence", { scope: "SOURCE", query: "b" });
  const sig2 = steeringDecision(state, limits(), Date.now(), 2, 4);
  assert.equal(sig2.kind, "duplicate");
  assert.equal(sig2.key, B);
  markSteeringSent(state, sig2);
  // 达到上限 2，第三次重复不再纠
  recordReadKey(state, "inspectCode", { side: "TARGET", path: "A.java", startLine: 1 });
  assert.equal(steeringDecision(state, limits(), Date.now(), 2, 5), null);
});

test("steeringDecision：软预算预警全局只发一次", () => {
  const state = createControllerState();
  const sig = steeringDecision(state, limits({ maxModelRequests: 8 }), Date.now(), 5, 1); // ceil(8*0.6)=5
  assert.equal(sig.kind, "softBudget");
  markSteeringSent(state, sig);
  assert.equal(steeringDecision(state, limits({ maxModelRequests: 8 }), Date.now(), 8, 20), null);
});

test("steeringDecision：软预算预警也可由工具数触发", () => {
  const state = createControllerState();
  const sig = steeringDecision(state, limits({ maxToolCalls: 12 }), Date.now(), 1, 9); // ceil(12*0.75)=9
  assert.equal(sig.kind, "softBudget");
});

test("softDeadlineWarningMs：min(60s, 总超时×25%)", () => {
  const now = Date.now();
  assert.equal(softDeadlineWarningMs({ deadlineEpochMs: now + 40_000, startedAtMs: now }), 10_000);
  assert.equal(softDeadlineWarningMs({ deadlineEpochMs: now + 200_000, startedAtMs: now }), 50_000);
  assert.equal(softDeadlineWarningMs({ deadlineEpochMs: now + 240_000, startedAtMs: now }), 60_000);
  assert.equal(softDeadlineWarningMs({ deadlineEpochMs: now + 1000, startedAtMs: now }), 250);
});

test("followUpDecision：未提交 / 曾被拒 / 只补一次 / 已接受", () => {
  const state = createControllerState();
  assert.equal(followUpDecision(state, false, false).kind, "missing");
  assert.equal(followUpDecision(state, false, false).message, missingFollowUpMessage);

  const rejected = createControllerState();
  rejected.lastSubmitRejection = "证据不存在";
  const sig = followUpDecision(rejected, false, false);
  assert.equal(sig.kind, "rejected");
  assert.match(sig.message, /证据不存在/);
  assert.match(sig.message, /尚未重新提交合法结果/);

  const sent = createControllerState();
  sent.followUpSent = true;
  assert.equal(followUpDecision(sent, false, false), null);
  assert.equal(followUpDecision(createControllerState(), true, false), null);
  assert.equal(followUpDecision(createControllerState(), false, true), null);
});
