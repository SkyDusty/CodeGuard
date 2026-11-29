import { createModels, createProvider, envApiKeyAuth, type Model } from "@earendil-works/pi-ai";
import { openAICompletionsApi } from "@earendil-works/pi-ai/api/openai-completions.lazy";

export function createQwen() {
  const endpoint = URL.parse(process.env.DASHSCOPE_BASE_URL ?? "https://dashscope.aliyuncs.com/compatible-mode/v1");
  if (!endpoint || endpoint.protocol !== "https:" || !endpoint.hostname.endsWith(".aliyuncs.com")
      || endpoint.username || endpoint.password || endpoint.search || endpoint.hash
      || !/^\/compatible-mode\/v1\/?$/.test(endpoint.pathname)) {
    throw new Error("DASHSCOPE_BASE_URL 必须是百炼 HTTPS Chat Completions 基础地址");
  }
  const model: Model<"openai-completions"> = {
    id: process.env.DASHSCOPE_MODEL ?? "qwen3.6-plus",
    name: "Qwen on DashScope",
    provider: "dashscope",
    api: "openai-completions",
    baseUrl: endpoint.href.replace(/\/$/, ""),
    reasoning: false,
    input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1_000_000,
    maxTokens: 2_048,
    compat: {
      supportsDeveloperRole: false,
      supportsReasoningEffort: false,
      supportsStore: false,
      maxTokensField: "max_completion_tokens",
    },
  };
  const models = createModels();
  models.setProvider(createProvider({
    id: model.provider,
    baseUrl: model.baseUrl,
    auth: { apiKey: envApiKeyAuth("DashScope", ["DASHSCOPE_API_KEY"]) },
    models: [model],
    api: openAICompletionsApi(),
  }));
  return { model, models, endpoint };
}
