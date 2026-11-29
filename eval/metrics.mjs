// 语义判分由独立 judgments 文件提供；自动统计不把“有 finding”当作检出。
export const fraction = (numerator, denominator) => denominator ? { numerator, denominator, rate: numerator / denominator } : null;
export function validateJudgment(judgment, findingCount, reportHash) {
  if (judgment.reportSha256 !== reportHash || typeof judgment.rationale !== 'string' || !judgment.rationale.trim()) throw new Error('判分必须绑定当前原始报告并填写理由');
  const indexes = ['matchedFindingIndexes', 'falsePositiveFindingIndexes', 'partialFindingIndexes'].flatMap(k => judgment[k] ?? []);
  if (indexes.some(i => !Number.isInteger(i) || i < 0 || i >= findingCount) || new Set(indexes).size !== indexes.length
      || indexes.length !== findingCount) throw new Error('每项 finding 需要且只能有一个合法判分索引');
}
export function keyCoverage(keys, snippets) {
  return fraction(keys.filter(k => snippets.some(s => s.path === k.path && s.side === k.side
    && s.startLine <= k.startLine && s.endLine >= k.endLine && (!s.truncated || s.endLine > k.endLine))).length, keys.length);
}
export function aggregate(rows) {
  const defect = rows.filter(r => r.defect); const normal = rows.filter(r => !r.defect);
  const sum = (field, key) => rows.reduce((n, r) => n + (r[field]?.[key] ?? 0), 0);
  const rates = field => fraction(sum(field, 'numerator'), sum(field, 'denominator'));
  const pending = rows.filter(r => r.completed && r.semanticReviewed === false).length;
  return { semanticPending: pending, detection: pending ? null : fraction(defect.filter(r => r.completed && r.detected).length, defect.length),
    falsePositive: pending ? null : fraction(normal.filter(r => r.falsePositive).length, normal.length),
    completion: fraction(rows.filter(r => r.completed).length, rows.length),
    citations: rates('citations'), evidence: rates('evidence'), testExecution: rates('testExecution'),
    verificationConsistency: rates('verificationConsistency'), keyEvidence: rates('keyEvidence'),
    requests: rows.reduce((n, r) => n + (r.requests ?? 0), 0), toolCalls: rows.reduce((n, r) => n + (r.toolCalls ?? 0), 0),
    inputTokens: rows.reduce((n, r) => n + (r.inputTokens ?? 0), 0), outputTokens: rows.reduce((n, r) => n + (r.outputTokens ?? 0), 0),
    usageMissing: rows.filter(r => r.inputTokens == null).length,
    requestCountMissing: rows.filter(r => r.requests == null).length,
    payloadBytes: rows.reduce((n, r) => n + (r.payloadBytes ?? 0), 0),
    retrievedSnippetBytes: rows.reduce((n, r) => n + (r.retrievedSnippetBytes ?? 0), 0),
    elapsedMillis: rows.reduce((n, r) => n + (r.elapsedMillis ?? 0), 0), dockerMillis: rows.reduce((n, r) => n + (r.dockerMillis ?? 0), 0) };
}
