import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { createServer } from "node:net";
import test from "node:test";
import { callJavaTool } from "../dist/java-tool.js";

test("Java 端口没有服务时返回明确错误", async () => {
  // 占用一个随机端口但不提供 HTTP 服务，避免依赖机器上的固定端口。
  const server = createServer((socket) => socket.destroy());
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    await assert.rejects(
      callJavaTool(server.address().port, randomUUID(), "getChangeSummary", "test-call"),
      /Java 工具服务不可用或请求超时/,
    );
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
