import { readFileSync, writeFileSync, mkdirSync, cpSync, existsSync, readdirSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { runBaseline, baselineRules } from './baseline.mjs';
import { reviewStrategy, reviewQuestion } from '../agent-runtime/dist/review-prompt.js';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const args = Object.fromEntries(Array.from({ length: Math.ceil((process.argv.length - 2) / 2) }, (_, i) => [process.argv[2 + i * 2].replace(/^--/, ''), process.argv[3 + i * 2]]));
const mode = args.mode ?? 'both'; const variant = args.variant ?? 'AST';
const strategy = reviewStrategy(args.strategy ?? 'contract-v1');
const reviewPrompt = strategy.prompt;
if (!['both', 'baseline', 'agent'].includes(mode) || !['AST', 'FULL_FILE'].includes(variant)) throw new Error('mode / variant 无效');
const out = resolve(args.out ?? `eval/results/${variant.toLowerCase()}-${Date.now()}`);
const data = resolve(args['data-dir'] ?? 'eval/service-data');
const port = Number(args.port ?? 8080);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('非法端口');
if (!process.env.DASHSCOPE_API_KEY || !process.env.CODEGUARD_LOCAL_TOKEN) throw new Error('需要模型 Key 和本机 token；请勿将其写入命令参数');
const cases = JSON.parse(readFileSync(resolve(root, args['cases-file'] ?? 'eval/cases.json'))).filter(c => !args.cases || args.cases.split(',').includes(c.id));
if (!cases.length) throw new Error('没有匹配案例');
if (existsSync(out) && readdirSync(out).length) throw new Error('输出目录必须为空；请使用新的 --out 保留每次失败和历史结果');
if (mode === 'baseline' && !args['initial-dir']) throw new Error('baseline 单独运行需 --initial-dir 指向已有 Agent 运行目录');
mkdirSync(out, { recursive: true });
const load = p => JSON.parse(readFileSync(p, 'utf8'));
const save = (p, v) => writeFileSync(p, JSON.stringify(v, null, 2) + '\n');
const hash = v => createHash('sha256').update(v).digest('hex');
const imageId = execFileSync('docker', ['image', 'inspect', '--format', '{{.Id}}', 'codeguard-runner:m3'], { encoding: 'utf8', windowsHide: true }).trim();
execFileSync('docker', ['info', '--format', '{{.ServerVersion}}'], { windowsHide: true, stdio: 'pipe' });
const api = async (path, body) => {
  const response = await fetch(`http://127.0.0.1:${port}${path}`, { method: body ? 'POST' : 'GET', headers: {
    Authorization: `Bearer ${process.env.CODEGUARD_LOCAL_TOKEN}`, ...(body ? { 'Content-Type': 'application/json' } : {}),
  }, body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(10000) });
  return { status: response.status, body: await response.json() };
};
const preflight = await api('/reviews/00000000-0000-0000-0000-000000000000');
if (preflight.status !== 404) throw new Error(`服务/认证预检失败 HTTP ${preflight.status}`);
const manifest = { startedAt: new Date().toISOString(), mode, variant, cases: cases.map(c => c.id),
  model: process.env.DASHSCOPE_MODEL ?? 'qwen3.6-plus', endpoint: process.env.DASHSCOPE_BASE_URL ?? 'https://dashscope.aliyuncs.com/compatible-mode/v1',
  temperature: 0, maxOutputTokens: 2048, imageId, promptVersion: strategy.version, agentPromptSha256: hash(reviewPrompt),
  baselinePromptSha256: hash(baselineRules), questionSha256: hash(reviewQuestion), lockSha256: hash(readFileSync(join(root, 'agent-runtime/package-lock.json'))),
  bundles: Object.fromEntries([...new Set(cases.map(c => c.bundle))].map(p => [p, hash(readFileSync(join(root, p)))])), results: [] };
save(join(out, 'manifest.json'), manifest);
for (const c of cases) {
  const outcome = { id: c.id, recorded: true };
  const caseDir = join(out, c.id); mkdirSync(caseDir, { recursive: true });
  const agentDir = join(caseDir, 'agent'); mkdirSync(agentDir, { recursive: true });
  try {
    if (mode !== 'baseline') {
      const started = Date.now();
      const submitted = await api('/reviews', { repoPath: resolve(root, c.repo), baseSha: c.baseSha, targetSha: c.targetSha,
        requestId: `m6-${variant}-${c.id}-${manifest.startedAt.replace(/[^A-Za-z0-9_-]/g, '')}` });
      save(join(caseDir, 'submission.json'), submitted);
      if (submitted.status !== 202) throw new Error(`SUBMISSION_HTTP_${submitted.status}`);
      const id = submitted.body.reviewId;
      let state = submitted.body; const states = [];
      while (true) {
        const queried = await api(`/reviews/${id}`);
        if (queried.status !== 200) throw new Error(`QUERY_HTTP_${queried.status}`);
        state = queried.body;
        if (states.at(-1)?.state !== state.state) states.push({ at: new Date().toISOString(), state: state.state });
        save(join(caseDir, 'states.json'), states);
        if (['COMPLETED', 'FAILED'].includes(state.state)) break;
        if (Date.now() - started > 660000) throw new Error('EVAL_POLL_TIMEOUT');
        await new Promise(r => setTimeout(r, 500));
      }
      save(join(agentDir, 'queried-job.json'), state);
      const source = join(data, id);
      for (const name of readdirSync(source)) {
        if (name === 'snapshot' || name.endsWith('.tmp')) continue;
        cpSync(join(source, name), join(agentDir, name), { recursive: true });
      }
      if (state.state === 'COMPLETED') {
        const report = await api(`/reviews/${id}/report`); save(join(agentDir, 'queried-report.json'), report);
        const checks = [];
        for (const e of report.body.evidence ?? []) {
          const r = await api(`/reviews/${id}/evidence/${e.evidenceId}`);
          checks.push({ kind: 'evidence', id: e.evidenceId, status: r.status, matches: r.status === 200 && JSON.stringify(r.body) === JSON.stringify(e) });
        }
        for (const v of report.body.verifications ?? []) {
          const r = await api(`/reviews/${id}/verifications/${v.verificationId}`);
          checks.push({ kind: 'verification', id: v.verificationId, status: r.status,
            matches: r.status === 200 && r.body.status === v.status && r.body.targetCommit === c.targetSha });
        }
        save(join(agentDir, 'api-checks.json'), checks);
      }
      const context = load(join(agentDir, 'initial-context.json'));
      if (context.contextMode !== variant) throw new Error('CONTEXT_MODE_MISMATCH');
      const startEvent = readFileSync(join(agentDir, 'agent-trace.jsonl'), 'utf8').trim().split('\n').map(JSON.parse).find(e => e.event === 'review_start');
      if (startEvent?.model !== manifest.model) throw new Error('AGENT_MODEL_MISMATCH');
      if (startEvent?.promptVersion !== strategy.version || startEvent.promptSha256 !== hash(reviewPrompt)) throw new Error('AGENT_STRATEGY_MISMATCH');
      outcome.model = startEvent.model;
      outcome.budgets = { maxModelRequests: context.maxModelRequests, maxToolCalls: context.maxToolCalls,
        taskSeconds: (Date.parse(state.deadlineAt) - Date.parse(state.startedAt)) / 1000 };
      save(join(caseDir, 'initial-summary.json'), context.initialSummary);
      outcome.agentCompleted = state.state === 'COMPLETED';
      console.log(`${c.id} ${variant} agent ${state.state} ${Date.now() - started}ms`);
    }
    if (mode !== 'agent') {
      if (mode === 'baseline') cpSync(join(resolve(args['initial-dir']), c.id, 'initial-summary.json'), join(caseDir, 'initial-summary.json'));
      const initial = load(join(caseDir, 'initial-summary.json'));
      if (initial.baseCommit !== c.baseSha || initial.targetCommit !== c.targetSha) throw new Error('INITIAL_COMMIT_MISMATCH');
      const baseline = await runBaseline(initial);
      if (baseline.model !== manifest.model) throw new Error('BASELINE_MODEL_MISMATCH');
      baseline.initialSummarySha256 = hash(JSON.stringify(initial));
      save(join(caseDir, 'baseline.json'), baseline);
      outcome.baselineCompleted = baseline.completed;
      console.log(`${c.id} baseline ${baseline.completed ? 'COMPLETED' : baseline.reason} ${baseline.elapsedMillis}ms`);
    }
    manifest.results.push(outcome);
  } catch (e) {
    // 失败案例仍在 manifest 和汇总分母中；不得用模拟结果补齐。
    const failure = { id: c.id, reason: e instanceof Error ? e.message : 'EVAL_ERROR' };
    save(join(caseDir, 'eval-failure.json'), failure); manifest.results.push(failure);
    console.log(`${c.id} evaluation failed: ${failure.reason}`);
  }
  save(join(out, 'manifest.json'), manifest);
}
manifest.endedAt = new Date().toISOString(); save(join(out, 'manifest.json'), manifest);
if (manifest.results.some(r => r.reason || r.agentCompleted === false || r.baselineCompleted === false)) process.exitCode = 1;
