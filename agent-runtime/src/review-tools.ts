// 六个工具都绑定当前任务；参数中没有仓库路径、任务 ID 或任意命令。
const string = { type: "string" };
const evidenceIds = { type: "array", items: { ...string, maxLength: 36 }, minItems: 1, maxItems: 6 };

export const codeTools = [
  { name: "getChangeSummary", description: "按 nextCursor 补查两个提交间的 Java diff 与变更证据，第一页已在初始数据中。",
    properties: { cursor: { type: "integer", minimum: 0 } }, required: [] },
  { name: "inspectCode", description: "读取指定提交和位置的真实源码，优先返回 AST 方法范围、evidenceId 及可用的 Target symbolId。",
    properties: { side: { type: "string", enum: ["BASE", "TARGET"] }, path: string,
      startLine: { type: "integer", minimum: 1 }, lineCount: { type: "integer", minimum: 1, maximum: 60 } },
    required: ["side", "path", "startLine"] },
  { name: "findReferences", description: "用 inspectCode 返回的 Target symbolId 查方法调用点。RESOLVED 为已解析，CANDIDATE 仅为候选。",
    properties: { symbolId: string, limit: { type: "integer", minimum: 1, maximum: 6 } }, required: ["symbolId"] },
  { name: "searchEvidence", description: "在 Target 标准源码或测试目录字面检索。TESTS 返回已有 JUnit 5 类及 testId，按相关类或方法名检索。",
    properties: { scope: { type: "string", enum: ["SOURCE", "TESTS"] }, query: { ...string, minLength: 1, maxLength: 120 },
      limit: { type: "integer", minimum: 1, maximum: 6 } }, required: ["scope", "query"] },
] as const;

export const reviewTools = [...codeTools,
  { name: "runVerification", description: "验证一个代码风险假设。只能选择本任务 TESTS 检索已经返回的 testId，并引用真实证据。Java 用固定 Docker 离线命令仅运行 Target 的所选测试类。相同选择复用结果。",
    properties: { testIds: { type: "array", items: { ...string, maxLength: 180 }, minItems: 1, maxItems: 3 },
      hypothesis: { ...string, minLength: 1, maxLength: 800 }, evidenceIds }, required: ["testIds", "hypothesis", "evidenceIds"] },
  { name: "submitReview", description: "结束审查并提交摘要、发现与覆盖说明。每项发现引用真实变更证据、inspectCode 源码证据及可选验证 ID。正常变更允许 findings 为空。Java 推导验证状态；合法提交后所有业务工具关闭。",
    properties: { summary: { ...string, minLength: 1, maxLength: 1_000 },
      coverageNote: { ...string, minLength: 1, maxLength: 3_000 },
      findings: { type: "array", maxItems: 10, items: { type: "object", additionalProperties: false,
        properties: { title: { ...string, minLength: 1, maxLength: 160 }, severity: { type: "string", enum: ["LOW", "MEDIUM", "HIGH", "CRITICAL"] },
          description: { ...string, minLength: 1, maxLength: 2_000 }, changeEvidenceIds: evidenceIds, codeEvidenceIds: evidenceIds,
          verificationIds: { type: "array", items: { ...string, maxLength: 36 }, maxItems: 3 } },
        required: ["title", "severity", "description", "changeEvidenceIds", "codeEvidenceIds"] } } },
    required: ["summary", "findings", "coverageNote"] },
] as const;

export function toolsForStrategy(version: string) {
  if (version === "m6-v1") return reviewTools;
  if (version !== "contract-v1") throw new Error("INVALID_REVIEW_STRATEGY");
  return reviewTools.map(tool => tool.name !== "submitReview" ? tool : {
    ...tool, properties: { ...tool.properties, findings: { ...tool.properties.findings,
      items: { ...tool.properties.findings.items,
        required: [...tool.properties.findings.items.required, "rationale"],
        properties: { ...tool.properties.findings.items.properties, rationale: {
          type: "object", additionalProperties: false,
          properties: Object.fromEntries(["triggerCondition", "expectedBehavior", "actualBehavior", "uncertainty"]
            .map(key => [key, { type: "string", minLength: 1, maxLength: 800 }])),
          required: ["triggerCondition", "expectedBehavior", "actualBehavior", "uncertainty"],
        } },
      },
    } },
  });
}

// 分支终结工具：模型不填 branchId（由 Node 包装层注入），不参与重复检索记账。
export const branchSummaryTool = {
  name: "submitBranchSummary", label: "submitBranchSummary",
  description: "结束本分支调查并提交结构化小结。仅本分支可用；证据 ID 全局共享，测试只发现不执行（testsFound 交主线统一验证）。",
  properties: {
    goal: { type: "string", minLength: 1, maxLength: 200 },
    conclusion: { type: "string", minLength: 1, maxLength: 800 },
    evidenceIds: { type: "array", items: { type: "string", maxLength: 36 }, minItems: 1, maxItems: 6 },
    testsFound: { type: "array", items: { type: "string", maxLength: 180 }, maxItems: 3 },
    uncertainties: { type: "string", minLength: 1, maxLength: 400 },
  },
  required: ["goal", "conclusion", "evidenceIds", "testsFound", "uncertainties"],
} as const;

/** 分支工具集：四个只读工具 + submitBranchSummary（物理移除 submitReview 与 runVerification）。 */
export function branchToolsForStrategy(version: string) {
  if (version !== "m6-v1" && version !== "contract-v1") throw new Error("INVALID_REVIEW_STRATEGY");
  return [...codeTools, branchSummaryTool];
}
