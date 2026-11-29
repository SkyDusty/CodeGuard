// 自动汇总运行事实；风险语义判分必须另填理由并绑定报告哈希。
import {readFileSync,writeFileSync,readdirSync,existsSync} from 'node:fs';
import {resolve,join} from 'node:path';
import {createHash} from 'node:crypto';
import {validateJudgment} from '../metrics.mjs';
const dir=resolve(process.argv[2]);const judgmentsPath=process.argv[3];
const load=p=>JSON.parse(readFileSync(p,'utf8'));
const labels=load('eval/contract/labels.json');
const coverageKeys=load('eval/contract/coverage.json');
const judgments=judgmentsPath?load(judgmentsPath):{};
const rows=[];
for(const group of readdirSync(dir)){
 const base=join(dir,group,'runs');if(!existsSync(join(base,'manifest.json')))continue;
 const manifest=load(join(base,'manifest.json'));
 for(const id of manifest.cases){
  const p=join(base,id,'agent');const reportPath=join(p,'report.json');
  const report=existsSync(reportPath)?load(reportPath):null;
  const stats=existsSync(join(p,'runtime-stats.json'))?load(join(p,'runtime-stats.json')):{};
  const job=existsSync(join(p,'queried-job.json'))?load(join(p,'queried-job.json')):{};
  const trace=existsSync(join(p,'tool-trace.jsonl'))?readFileSync(join(p,'tool-trace.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse):[];
  const agentTrace=existsSync(join(p,'agent-trace.jsonl'))?readFileSync(join(p,'agent-trace.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse):[];
  const calls=trace.filter(e=>e.event==='tool_start');
  const key=`${group}/${id}`;const hash=report?createHash('sha256').update(readFileSync(reportPath)).digest('hex'):null;
  const judgement=judgments[key];
  if(judgement&&!report)throw Error('Cannot judge missing report: '+key);
  if(judgement)validateJudgment(judgement,report.findings.length,hash);
  const api=existsSync(join(p,'api-checks.json'))?load(join(p,'api-checks.json')):[];
  const keys=coverageKeys[id]??[];
  const covered=keys.filter(k=>report?.codeCoverage?.some(c=>c.side==='TARGET'&&c.commit===report.targetCommit&&c.path===k.path
    &&c.reads.some(r=>r.startLine<=k.startLine&&r.endLine-(r.partialLastLine?1:0)>=k.endLine))).length;
  const completed=job.state==='COMPLETED'&&report!==null&&!existsSync(join(base,id,'eval-failure.json'));
  rows.push({key,id,strategy:manifest.promptVersion,completed,
   split:id==='C03'?'development':['C07','C08','C09','C10'].includes(id)?'frozen-evaluation':'regression',
   keySourceCoverage:keys.length?{numerator:covered,denominator:keys.length}:null,
   reportSha256:hash,report:reportPath,findings:report?.findings?.length??null,
   semanticReviewed:!!judgement,authorConfirmed:false,detected:judgement?completed&&judgement.matchedFindingIndexes.length>0:null,
   falsePositive:judgement?completed&&judgement.falsePositiveFindingIndexes.length>0:null,
   defect:labels[id]?.defect??(id==='C03'||id==='C01'||id==='C02'),
   tools:calls.map(e=>e.tool),requests:stats.requests??null,toolCalls:stats.toolCalls??null,
   inputTokens:stats.usageAvailable?stats.inputTokens+stats.cacheReadTokens+stats.cacheWriteTokens:null,
   outputTokens:stats.usageAvailable?stats.outputTokens:null,elapsedMillis:stats.elapsedMillis??null,
   costIncomplete:!stats.usageAvailable,
   observedInputTokenLowerBound:agentTrace.filter(e=>e.event==='model_turn_end').reduce((n,e)=>n+e.usage.input+e.usage.cacheRead+e.usage.cacheWrite,0),
   failure:existsSync(join(base,id,'eval-failure.json'))?load(join(base,id,'eval-failure.json')).reason:(job.failureReason??stats.reason??''),
   verifications:report?.verifications?.map(v=>({id:v.verificationId,status:v.status,elapsedMillis:v.elapsedMillis}))??[],
   evidenceChecks:api.filter(c=>c.kind==='evidence').length,evidenceMatches:api.filter(c=>c.kind==='evidence'&&c.status===200&&c.matches).length,
   sourcePaths:[...new Set(report?.codeCoverage?.filter(c=>c.side==='TARGET').map(c=>c.path)??[])],
  });
 }
}
// 预检失败也保留计划案例；不能只统计产出 manifest 的成功组。
const plans=existsSync(join(dir,'planned.json'))?load(join(dir,'planned.json')):existsSync(join(dir,'execution.json'))?load(join(dir,'execution.json')):[];
for(const group of plans) {
 for(const id of group.cases.split(',')) {
  const key=`${group.group.split(/[\\/]/).at(-1)}/${id}`;
  if(!rows.some(r=>r.key===key)) rows.push({key,id,strategy:group.strategy,completed:false,
    semanticReviewed:false,detected:null,falsePositive:null,defect:labels[id]?.defect??['C01','C02','C03'].includes(id),
    requests:null,toolCalls:null,inputTokens:null,outputTokens:null,elapsedMillis:null,costIncomplete:true,
    failure:'NO_RECORDED_CASE_RESULT',tools:[]});
 }
}
const result={note:'自动统计为执行事实；语义判分为 Codex 辅助草案仍待项目作者确认。缺失判分不能算正确。',rows};
writeFileSync(join(dir,'summary.json'),JSON.stringify(result,null,2));
console.log(rows.map(r=>`${r.key} ${r.completed?'COMPLETED':'FAILED'} findings=${r.findings} requests=${r.requests} ${r.tools.join(' -> ')}`).join('\n'));
