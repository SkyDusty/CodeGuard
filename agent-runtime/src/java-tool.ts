export interface ChangeSummary {
  probeCode: string;
  changedFiles: number;
}

export async function callJavaTool(
  port: number,
  localToken: string,
  tool: string,
  callId: string,
  args: unknown = {},
  signal?: AbortSignal,
): Promise<ChangeSummary> {
  const result = await requestReviewTool(port, localToken, "m1-demo", tool, callId, args, signal) as ChangeSummary | null;
  if (!result || typeof result.probeCode !== "string"
      || !/^cg-[0-9a-f-]{36}$/.test(result.probeCode) || !Number.isInteger(result.changedFiles)) {
    throw new Error("Java 工具返回无效的变更摘要");
  }
  return result;
}

export async function requestReviewTool(
  port: number,
  localToken: string,
  reviewId: string,
  tool: string,
  callId: string,
  args: unknown,
  signal?: AbortSignal,
  timeoutMs = 4_000,
): Promise<unknown> {
  const timeout = AbortSignal.timeout(timeoutMs);
  const endpoint = `http://127.0.0.1:${port}/internal/reviews/${encodeURIComponent(reviewId)}/tools/${encodeURIComponent(tool)}`;
  let response: Response;
  try {
    // 内部请求只带本机 token，禁止重定向，以免凭证离开 loopback。
    response = await fetch(endpoint, {
      method: "POST",
      redirect: "error",
      headers: {
        Authorization: `Bearer ${localToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ callId, args }),
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    });
  } catch {
    throw new Error("Java 工具服务不可用或请求超时");
  }
  if (!response.ok) {
    const error = await response.json().catch(() => ({})) as { message?: string };
    const detail = typeof error.message === "string" ? `：${error.message.slice(0, 300)}` : "";
    throw new Error(`Java 工具请求失败（HTTP ${response.status}）${detail}`);
  }

  return response.json().catch(() => {
    throw new Error("Java 工具返回无效 JSON");
  });
}
