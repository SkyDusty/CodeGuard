import { createQwen } from '../agent-runtime/dist/qwen.js';
import { reviewQuestion } from '../agent-runtime/dist/review-prompt.js';

export const baselineRules = `你是 Java 代码审查助手。审查用户提供的提交 diff，报告有根据的行为风险；正常改动允许 findings 为空。没有完整上下文时明确说明不确定性，不推断未提供的业务意图。只返回 JSON：{"summary":"...","findings":[{"title":"...","severity":"LOW|MEDIUM|HIGH|CRITICAL","description":"机制和影响","path":"提交内相对路径","side":"BASE|TARGET","startLine":1,"endLine":1}],"coverageNote":"未覆盖范围"}。不声称执行过测试，不声称查看过未提供代码。`;

/** 单次请求，无工具、无自动修复；解析失败也作为真实失败保存。 */
export async function runBaseline(initialSummary) {
  const { model, models } = createQwen();
  const started = Date.now();
  let payloadBytes = 0;
  const trace = [];
  try {
    const response = await models.streamSimple(model, {
      systemPrompt: baselineRules,
      messages: [{ role: 'user', content: reviewQuestion + JSON.stringify(initialSummary), timestamp: Date.now() }],
    }, { temperature: 0, maxTokens: 2048, maxRetries: 0, signal: AbortSignal.timeout(45000),
      onPayload: payload => {
        const actual = { ...payload, enable_thinking: false };
        payloadBytes = Buffer.byteLength(JSON.stringify(actual));
        trace.push({ event: 'model_payload', bytes: payloadBytes }); return actual;
      },
      onResponse: ({ status }) => trace.push({ event: 'model_http_response', httpStatus: status }),
    }).result();
    const text = response.content.filter(b => b.type === 'text').map(b => b.text).join('\n');
    let report;
    let reason = '';
    try {
      report = JSON.parse(text.replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/, ''));
      if (!report || typeof report.summary !== 'string' || !Array.isArray(report.findings) || typeof report.coverageNote !== 'string'
          || report.findings.some(f => !f || typeof f.title !== 'string' || typeof f.description !== 'string'
            || !['LOW', 'MEDIUM', 'HIGH', 'CRITICAL'].includes(f.severity) || typeof f.path !== 'string'
            || !['BASE', 'TARGET'].includes(f.side) || !Number.isInteger(f.startLine) || !Number.isInteger(f.endLine)
            || f.startLine < 1 || f.endLine < f.startLine)) throw new Error();
    } catch { reason = 'INVALID_STRUCTURED_OUTPUT'; }
    if (['error', 'aborted'].includes(response.stopReason)) reason = 'MODEL_ERROR_OR_TIMEOUT';
    return { completed: !reason, reason, model: model.id, responseModel: response.model, requests: 1,
      elapsedMillis: Date.now() - started, payloadBytes, usage: response.usage, stopReason: response.stopReason, report, rawText: text, trace };
  } catch {
    return { completed: false, reason: 'MODEL_REQUEST_FAILED', model: model.id, requests: 1,
      elapsedMillis: Date.now() - started, payloadBytes, usage: null, trace };
  }
}
