import { readFileSync, writeFileSync, existsSync, mkdirSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { aggregate, fraction, keyCoverage, validateJudgment } from './metrics.mjs';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const args = Object.fromEntries(Array.from({ length: Math.ceil((process.argv.length - 2) / 2) }, (_, i) => [process.argv[2 + 2 * i].replace(/^--/, ''), process.argv[3 + 2 * i]]));
const load = (p, fallback = null) => existsSync(p) ? JSON.parse(readFileSync(p, 'utf8')) : fallback;
const lines = p => existsSync(p) ? readFileSync(p, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse) : [];
const cases = load(join(root, 'eval/cases.json'));
const labels = load(join(root, 'eval/labels.json'));
const judgments = load(resolve(args.judgments ?? 'eval/judgments.json'), {});
const groups = {};
for (const run of (args.runs ?? 'eval/results/ast-real,eval/results/full-real').split(',')) {
  const dir = resolve(run); const manifest = load(join(dir, 'manifest.json'));
  if (!manifest) throw new Error(`缺少 manifest: ${run}`);
  for (const mode of manifest.mode === 'both' ? ['agent', 'baseline'] : [manifest.mode]) {
    const group = `${manifest.variant}_${mode}`; const rows = groups[group] ??= [];
    for (const id of manifest.cases) {
      const c = cases.find(c => c.id === id); const label = labels[id];
      const baseDir = join(dir, id); const agent = mode === 'agent'; const sub = join(baseDir, 'agent');
      const job = load(join(sub, 'queried-job.json'));
      const baseline = load(join(baseDir, 'baseline.json'));
      const report = agent ? load(join(sub, 'report.json')) : baseline?.report;
      const stats = agent ? load(join(sub, 'runtime-stats.json')) : baseline;
      const recorded = manifest.results.some(r => r.id === id && r.recorded === true) && !existsSync(join(baseDir, 'eval-failure.json'));
      const completed = recorded && (agent ? job?.state === 'COMPLETED' : baseline?.completed === true);
      const findingList = report?.findings ?? [];
      const judgment = judgments[group]?.[id];
      if (judgment && report) validateJudgment(judgment, findingList.length, createHash('sha256').update(JSON.stringify(report)).digest('hex'));
      if (completed && !judgment) console.warn(`未语义复核: ${group}/${id}`);
      const findingEvidence = agent ? [...new Map(findingList.flatMap(f => [...f.changeEvidence, ...f.codeEvidence]).map(e => [e.evidenceId, e])).values()] : findingList;
      function validCitation(e) {
        if (!e || !['BASE', 'TARGET'].includes(e.side) || !Number.isInteger(e.startLine) || !Number.isInteger(e.endLine)
            || e.startLine < 1 || e.endLine < e.startLine || typeof e.path !== 'string' || e.path.startsWith('/') || e.path.includes('..')) return false;
        try {
          const sha = c[e.side === 'BASE' ? 'baseSha' : 'targetSha'];
          const source = execFileSync('git', ['-C', resolve(root, c.repo), 'show', `${sha}:${e.path}`], { encoding: 'utf8', windowsHide: true });
          const sourceLines = source.replace(/\r/g, '').split('\n'); if (sourceLines.at(-1) === '') sourceLines.pop();
          if (e.endLine > sourceLines.length) return false;
          if (!agent) return true;
          const actual = sourceLines.slice(e.startLine - 1, e.endLine).join('\n');
          return e.commit === sha && (actual === e.snippet || (e.truncated && actual.startsWith(e.snippet)));
        } catch { return false; }
      }
      const checks = load(join(sub, 'api-checks.json'), []);
      const evidenceChecks = checks.filter(x => x.kind === 'evidence');
      const toolTrace = agent ? lines(join(sub, 'tool-trace.jsonl')) : [];
      const inspections = toolTrace.filter(e => e.event === 'tool_end' && e.tool === 'inspectCode').map(e => e.result);
      const initial = load(join(baseDir, 'initial-summary.json'));
      const summaries = [initial, ...toolTrace.filter(e => e.event === 'tool_end' && e.tool === 'getChangeSummary').map(e => e.result)];
      const retrieved = [...inspections, ...summaries.flatMap(s => [s?.change?.base, s?.change?.target].filter(Boolean))];
      const verifications = agent ? (report?.verifications ?? []) : [];
      const records = verifications.map(v => load(join(sub, 'verifications', `${v.verificationId}.json`)));
      const executed = records.flatMap(v => v?.classes ?? []).filter(x => x.tests > x.skipped).map(x => x.testId);
      const consistent = verifications.filter((v, i) => {
        const record = records[i];
        return record && record.reviewId === job.reviewId && record.targetCommit === c.targetSha && record.status === v.status
          && JSON.stringify(record.classes) === JSON.stringify(v.classes) && record.cleanupSucceeded
          && checks.some(x => x.kind === 'verification' && x.id === v.verificationId && x.matches);
      }).length;
      const trace = agent ? lines(join(sub, 'agent-trace.jsonl')) : [];
      const usage = baseline?.usage;
      const initialContext = agent ? load(join(sub, 'initial-context.json')) : null;
      rows.push({ id, split: c.split, defect: label.defect, completed, reviewId: agent ? job?.reviewId : null,
        reason: completed ? '' : !recorded ? (manifest.results.find(r => r.id === id)?.reason ?? 'EVALUATION_NOT_RECORDED')
          : agent ? (job?.failureReason ?? 'MISSING_TASK_RESULT') : (baseline?.reason ?? 'NOT_EXECUTED'),
        semanticReviewed: !!judgment, detected: completed && (judgment?.matchedFindingIndexes?.length ?? 0) > 0,
        model: agent ? trace.find(e => e.event === 'review_start')?.model : baseline?.model,
        initialDiffHashWithoutEvidenceIds: initial ? createHash('sha256').update(JSON.stringify(initial, (key, value) => key === 'evidenceId' ? undefined : value)).digest('hex') : null,
        baselineSharesExactInitialInput: baseline && initial ? baseline.initialSummarySha256 === createHash('sha256').update(JSON.stringify(initial)).digest('hex') : null,
        falsePositive: (judgment?.falsePositiveFindingIndexes?.length ?? 0) > 0,
        findingCount: findingList.length, judgment: judgment ?? null,
        citations: fraction(findingEvidence.filter(validCitation).length, findingEvidence.length),
        evidence: agent ? fraction(evidenceChecks.filter(x => x.matches).length, evidenceChecks.length) : null,
        keyEvidence: agent ? keyCoverage(label.keyEvidence, retrieved) : null,
        testExecution: agent && label.tests.length ? fraction(label.tests.filter(t => executed.includes(t)).length, label.tests.length) : null,
        verificationConsistency: agent ? fraction(consistent, verifications.length) : null,
        requests: stats?.requests ?? (trace.length ? trace.filter(e => e.event === 'model_request').length : null),
        toolCalls: agent ? stats?.toolCalls ?? (trace.length ? trace.filter(e => e.event === 'tool_start').length : null) : 0,
        budgets: agent ? { maxModelRequests: initialContext?.maxModelRequests, maxToolCalls: initialContext?.maxToolCalls,
          taskSeconds: job?.deadlineAt && job?.startedAt ? (Date.parse(job.deadlineAt) - Date.parse(job.startedAt)) / 1000 : null } : { requests: 1 },
        inputTokens: agent ? (stats?.usageAvailable ? stats.inputTokens + stats.cacheReadTokens + stats.cacheWriteTokens : null)
          : usage ? usage.input + usage.cacheRead + usage.cacheWrite : null,
        outputTokens: agent ? (stats?.usageAvailable ? stats.outputTokens : null) : usage?.output ?? null,
        cacheReadTokens: agent ? stats?.cacheReadTokens ?? null : usage?.cacheRead ?? null,
        cacheWriteTokens: agent ? stats?.cacheWriteTokens ?? null : usage?.cacheWrite ?? null,
        payloadBytes: stats?.payloadBytes ?? (trace.length ? trace.filter(e => e.event === 'model_payload').reduce((n, e) => n + e.bytes, 0) : null),
        costIncomplete: !stats || (agent ? !stats.usageAvailable : !usage),
        observedInputTokenLowerBound: agent ? trace.filter(e => e.event === 'model_turn_end').reduce((n, e) => n + e.usage.input + e.usage.cacheRead + e.usage.cacheWrite, 0) : usage?.input ?? null,
        elapsedMillis: stats?.elapsedMillis ?? (job?.finishedAt && job?.startedAt ? Date.parse(job.finishedAt) - Date.parse(job.startedAt) : null),
        dockerMillis: records.reduce((n, v) => n + (v?.elapsedMillis ?? 0), 0),
        toolPath: trace.filter(e => e.event === 'tool_start').map(e => e.name),
        toolErrors: toolTrace.filter(e => e.event === 'tool_error').map(e => ({ tool: e.tool, reason: e.reason ?? e.error })),
        verificationResults: verifications.map(v => ({ id: v.verificationId, status: v.status, tests: v.selectedTestIds })),
        retrievedSnippetBytes: inspections.reduce((n, e) => n + Buffer.byteLength(e.snippet), 0),
        source: run.replaceAll('\\', '/') + '/' + id,
      });
    }
  }
}
const result = { generatedAt: new Date().toISOString(), note: '语义判分为有理由的 Codex 辅助人工复核草案，等待项目作者审核；非独立盲评、非另一个 LLM 裁判。',
  groups: Object.fromEntries(Object.entries(groups).map(([k, rows]) => [k, { metrics: aggregate(rows), rows }])) };
if (groups.AST_agent && groups.FULL_FILE_agent) {
  const ast = groups.AST_agent.filter(a => groups.FULL_FILE_agent.some(f => f.id === a.id));
  const full = groups.FULL_FILE_agent.filter(f => ast.some(a => a.id === f.id));
  result.contextComparison = { cases: ast.map(a => a.id), ast: aggregate(ast), fullFile: aggregate(full),
    sameModelBudgetsAndDiff: ast.every(a => full.some(f => f.id === a.id && f.model === a.model
      && JSON.stringify(f.budgets) === JSON.stringify(a.budgets) && f.initialDiffHashWithoutEvidenceIds === a.initialDiffHashWithoutEvidenceIds)),
    note: '只比较相同案例；Evidence UUID 不同不改变 diff 内容。实际工具选择可能不同，不能将全部差额归因于裁剪。' };
}
const out = resolve(args.out ?? 'eval/results/summary'); mkdirSync(out, { recursive: true });
writeFileSync(join(out, 'summary.json'), JSON.stringify(result, null, 2) + '\n');
let md = '| 组 | 案例 | 完成 | 语义检出 | 发现数 | 输入 Token | 输出 Token | 请求/工具 | 秒 | Docker 秒 |\n|---|---|---|---|---:|---:|---:|---|---:|---:|\n';
for (const [group, rows] of Object.entries(groups)) for (const r of rows) md += `| ${group} | ${r.id} | ${r.completed} | ${r.defect ? (r.semanticReviewed ? r.detected : '待复核') : '正常'} | ${r.findingCount} | ${r.inputTokens ?? '未知'} | ${r.outputTokens ?? '未知'} | ${r.requests ?? '?'}/${r.toolCalls ?? '?'} | ${r.elapsedMillis == null ? '未知' : (r.elapsedMillis / 1000).toFixed(2)} | ${(r.dockerMillis / 1000).toFixed(2)} |\n`;
writeFileSync(join(out, 'table.md'), md);
console.log(JSON.stringify(Object.fromEntries(Object.entries(result.groups).map(([k, v]) => [k, v.metrics])), null, 2));
