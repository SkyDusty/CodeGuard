// 离线核对已经保存的真实产物；不执行模型，也不改写原始报告。
import {readFileSync,writeFileSync,readdirSync} from 'node:fs';
import {join} from 'node:path';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
const load=p=>JSON.parse(readFileSync(p,'utf8'));
const hash=p=>createHash('sha256').update(readFileSync(p)).digest('hex');
const all=[];let checks=0,refAttempts=0,refSuccess=0,methodReads=0;
const gitSources=new Map(),initialHashes=new Map();
for(const phase of ['pilot-live','frozen-live']) {
 const dir=`eval/contract/results/${phase}`;
 for(const row of load(join(dir,'summary.json')).rows) {
  const [group,id]=row.key.split('/');const p=join(dir,group,'runs',id,'agent');
  const report=load(join(p,'report.json')),job=load(join(p,'queried-job.json')),stats=load(join(p,'runtime-stats.json'));
  assert.equal(job.state,'COMPLETED');assert.equal(report.reviewId,job.reviewId);
  assert.equal(report.baseCommit,job.input.baseSha);assert.equal(report.targetCommit,job.input.targetSha);
  assert.equal(hash(join(p,'report.json')),row.reportSha256);
  assert.deepEqual(load(join(p,'queried-report.json')).body,report);
  const events=readFileSync(join(p,'agent-trace.jsonl'),'utf8').trim().split('\n').map(JSON.parse);
  const tools=readFileSync(join(p,'tool-trace.jsonl'),'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(events.filter(e=>e.event==='model_request').length,stats.requests);
  assert.equal(events.filter(e=>e.event==='tool_start').length,stats.toolCalls);
  const start=events.find(e=>e.event==='review_start');assert.equal(start.promptVersion,row.strategy);
  assert.ok(start.promptSha256&&start.toolsSha256);
  const initial=load(join(p,'initial-context.json'));assert.equal(initial.strategy,row.strategy);
  const initialHash=createHash('sha256').update(JSON.stringify(initial.initialSummary,(key,value)=>key==='evidenceId'?undefined:value)).digest('hex');
  if(initialHashes.has(id))assert.equal(initialHashes.get(id),initialHash,'different initial diff for '+id);
  else initialHashes.set(id,initialHash);
  assert.equal(initial.maxModelRequests,16);assert.equal(initial.maxToolCalls,24);
  const manifest=load(join(dir,group,'runs/manifest.json'));assert.equal(start.promptSha256,manifest.agentPromptSha256);
  const ids=new Set(report.evidence.map(e=>e.evidenceId));
  for(const evidence of report.evidence) {
   assert.deepEqual(load(join(p,'evidence',evidence.evidenceId+'.json')),evidence);
   assert.equal(evidence.commit,evidence.side==='TARGET'?report.targetCommit:report.baseCommit);
   const sourceKey=report.repository+evidence.commit+evidence.path;
   if(!gitSources.has(sourceKey)) {
    const text=execFileSync('git',['-C',report.repository,'show',`${evidence.commit}:${evidence.path}`],{encoding:'utf8',windowsHide:true});
    const lines=text.split(/\r\n|\n|\r/);if(lines.at(-1)==='')lines.pop();gitSources.set(sourceKey,lines);
   }
   const expected=gitSources.get(sourceKey).slice(evidence.startLine-1,evidence.endLine).join('\n');
   assert.ok(expected.startsWith(evidence.snippet),'evidence differs from Git');
   checks++;
  }
  for(const f of report.findings) {
   for(const e of [...f.changeEvidence,...f.codeEvidence])assert.ok(ids.has(e.evidenceId));
   if(row.strategy==='contract-v1')for(const field of ['triggerCondition','expectedBehavior','actualBehavior','uncertainty'])assert.ok(f.rationale[field].trim());
  }
  for(const coverage of report.codeCoverage)for(const read of coverage.reads) {
   const actual=report.evidence.find(e=>e.evidenceId===read.evidenceId);assert.ok(actual);
   assert.equal(actual.path,coverage.path);assert.equal(actual.commit,coverage.commit);
   assert.equal(actual.startLine,read.startLine);assert.equal(actual.endLine,read.endLine);
   assert.ok(tools.some(e=>e.event==='tool_end'&&e.tool==='inspectCode'&&e.result.evidenceId===read.evidenceId));
  }
  for(const v of report.verifications) {
   const raw=load(join(p,'verifications',v.verificationId+'.json'));
   assert.equal(raw.reviewId,report.reviewId);assert.equal(raw.targetCommit,report.targetCommit);
   assert.equal(raw.status,v.status);assert.deepEqual(raw.classes,v.classes);assert.equal(raw.cleanupSucceeded,true);
  }
  assert.ok(load(join(p,'api-checks.json')).every(c=>c.status===200&&c.matches));
  refAttempts+=tools.filter(e=>e.event==='tool_start'&&e.tool==='findReferences').length;
  refSuccess+=tools.filter(e=>e.event==='tool_end'&&e.tool==='findReferences').length;
  methodReads+=tools.filter(e=>e.event==='tool_end'&&e.tool==='inspectCode'&&e.result.method!==null).length;
  all.push(row);
 }
}
const aggregate=rs=>({runs:rs.length,completed:rs.filter(r=>r.completed).length,
 strictDetected:rs.filter(r=>r.defect&&r.detected).length,defectRuns:rs.filter(r=>r.defect).length,
 falsePositive:rs.filter(r=>!r.defect&&r.falsePositive).length,normalRuns:rs.filter(r=>!r.defect).length,
 requests:rs.reduce((n,r)=>n+r.requests,0),toolCalls:rs.reduce((n,r)=>n+r.toolCalls,0),
 inputTokens:rs.reduce((n,r)=>n+r.inputTokens,0),outputTokens:rs.reduce((n,r)=>n+r.outputTokens,0),
 elapsedMillis:rs.reduce((n,r)=>n+r.elapsedMillis,0),evidenceChecks:rs.reduce((n,r)=>n+r.evidenceChecks,0),
 verifications:rs.reduce((n,r)=>n+r.verifications.length,0),dockerMillis:rs.flatMap(r=>r.verifications).reduce((n,r)=>n+r.elapsedMillis,0),
 keySourceNumerator:rs.reduce((n,r)=>n+(r.keySourceCoverage?.numerator??0),0),keySourceDenominator:rs.reduce((n,r)=>n+(r.keySourceCoverage?.denominator??0),0)});
const groups={};for(const split of ['development','frozen-evaluation','regression'])for(const strategy of ['m6-v1','contract-v1']) {
 const rows=all.filter(r=>r.split===split&&r.strategy===strategy);if(rows.length)groups[`${split}/${strategy}`]=aggregate(rows);
}
let frozenChecks=0;
for(const name of ['freeze.json','runtime-hashes.json'])for(const [p,expected] of Object.entries(load(`eval/contract/results/frozen-live/${name}`).hashes)) {
 assert.equal(hash(p),expected,p+' changed after freeze');frozenChecks++;
}
const result={note:'运行事实离线校验；严格语义计分仍为 Codex 辅助草案，待作者确认。',total:aggregate(all),groups,
 evidenceFileChecks:checks,gitSourceVersionsChecked:gitSources.size,sameInitialDiffCases:initialHashes.size,refAttempts,refSuccess,methodReads,frozenChecks};
writeFileSync('eval/contract/validation/result-audit.json',JSON.stringify(result,null,2));
console.log(JSON.stringify(result,null,2));
