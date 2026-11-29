// 生成待人工填写的逐 finding 判分表；不执行模型裁判、不预填“检出”。
import { readFileSync, writeFileSync, existsSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { createHash } from 'node:crypto';
const [run, out] = process.argv.slice(2);
if (!run || !out) throw new Error('node eval/judge-template.mjs <run-dir> <new-judgments.json>');
if (existsSync(out)) throw new Error('判分文件已存在，请勿覆盖人工记录');
const manifest = JSON.parse(readFileSync(join(resolve(run), 'manifest.json')));
const result = { _review: { author: '待填写审核者', criterion: '依据 labels.json 的具体机制和位置；逐项填写匹配、误报或未证实风险的索引与理由。只有确定完成复核才将文件传给 summarize。' } };
for (const mode of manifest.mode === 'both' ? ['agent', 'baseline'] : [manifest.mode]) {
  const group = result[`${manifest.variant}_${mode}`] = {};
  for (const id of manifest.cases) {
    const p = join(resolve(run), id, mode === 'agent' ? 'agent/report.json' : 'baseline.json');
    if (!existsSync(p)) continue;
    const raw = JSON.parse(readFileSync(p)); const report = mode === 'agent' ? raw : raw.report;
    if (!report) continue;
    group[id] = { reportSha256: createHash('sha256').update(JSON.stringify(report)).digest('hex'),
      matchedFindingIndexes: [], falsePositiveFindingIndexes: [], partialFindingIndexes: [],
      testNarrativeConsistent: null, rationale: '', findingCountToReview: report.findings.length };
  }
}
writeFileSync(out, JSON.stringify(result, null, 2) + '\n');
