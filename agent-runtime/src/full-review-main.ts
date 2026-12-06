import { runBranchedReview, validateStart, type ReviewStart } from "./full-review.js";

async function main() {
  if (!process.env.CODEGUARD_LOCAL_TOKEN?.trim() || !process.env.DASHSCOPE_API_KEY?.trim()) {
    throw new Error("MISSING_CREDENTIALS");
  }
  // 只有一份启动 JSON；HTTP 仍负责所有工具请求与回执。
  let input = "";
  for await (const chunk of process.stdin) {
    input += chunk;
    if (Buffer.byteLength(input) > 131_072) { throw new Error("START_CONTEXT_LIMIT"); }
  }
  const start = JSON.parse(input) as ReviewStart;
  validateStart(start);
  const result = await runBranchedReview(start);
  process.exitCode = result.success ? 0 : 1;
}

main().catch(() => {
  console.log(JSON.stringify({ ts: new Date().toISOString(), event: "runtime_end", success: false, reason: "RUNTIME_START_FAILED" }));
  process.exitCode = 1;
});
