import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,mkdirSync,writeFileSync,readFileSync,rmSync} from 'node:fs';
import {join,resolve,sep} from 'node:path';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';

// 这里只测试统计分母/缺失用量，临时数据不进入真实评测目录。
function fixture(work) {
 const dir=mkdtempSync(resolve('tmp/cr-summary-unit-'));
 const save=(path,v)=>{mkdirSync(resolve(path,'..'),{recursive:true});writeFileSync(path,JSON.stringify(v));};
 const run=judgments=>{
  const args=['eval/contract/summarize.mjs',dir];
  if(judgments){save(join(dir,'judgments.json'),judgments);args.push(join(dir,'judgments.json'));}
  execFileSync(process.execPath,args,{stdio:'pipe',windowsHide:true});
  return JSON.parse(readFileSync(join(dir,'summary.json'))).rows;
 };
 try{return work({dir,save,run});}finally{
  assert.ok(dir.startsWith(resolve('tmp')+sep),'cleanup must stay inside workspace tmp');
  rmSync(dir,{recursive:true,force:true});
 }
}

test('未产出manifest的计划案例仍保留，未知用量不补零',()=>fixture(({dir,save,run})=>{
 save(join(dir,'planned.json'),[{group:join(dir,'1-m6-v1'),strategy:'m6-v1',cases:'C07,C08'}]);
 const rows=run();assert.equal(rows.length,2);
 assert.ok(rows.every(r=>!r.completed&&r.inputTokens===null&&r.costIncomplete));
}));

test('缓存输入计入总量，末行前缀不能覆盖关键代码行',()=>fixture(({dir,save,run})=>{
 const base=join(dir,'1-m6-v1/runs');const p=join(base,'C07/agent');
 save(join(base,'manifest.json'),{cases:['C07'],promptVersion:'m6-v1'});
 save(join(p,'queried-job.json'),{state:'COMPLETED'});
 save(join(p,'runtime-stats.json'),{usageAvailable:true,inputTokens:5,cacheReadTokens:10,cacheWriteTokens:2,outputTokens:4});
 save(join(p,'report.json'),{targetCommit:'abc',findings:[],codeCoverage:[
  {side:'TARGET',commit:'abc',path:'src/main/java/example/CapacityPolicy.java',reads:[{startLine:1,endLine:5,partialLastLine:true}]},
  {side:'TARGET',commit:'abc',path:'src/main/java/example/CapacityService.java',reads:[{startLine:1,endLine:8,partialLastLine:false}]}
 ]});
 const [r]=run();assert.equal(r.inputTokens,17);assert.equal(r.outputTokens,4);
 assert.deepEqual(r.keySourceCoverage,{numerator:1,denominator:2});
}));

test('失败任务即使残留带判分报告，也不能算严格检出',()=>fixture(({dir,save,run})=>{
 const base=join(dir,'1-m6-v1/runs');const p=join(base,'C07/agent');
 save(join(base,'manifest.json'),{cases:['C07'],promptVersion:'m6-v1'});
 save(join(p,'queried-job.json'),{state:'FAILED'});
 save(join(p,'report.json'),{findings:[{}]});
 const hash=createHash('sha256').update(readFileSync(join(p,'report.json'))).digest('hex');
 const [r]=run({'1-m6-v1/C07':{reportSha256:hash,rationale:'unit only',matchedFindingIndexes:[0],falsePositiveFindingIndexes:[],partialFindingIndexes:[]}});
 assert.equal(r.completed,false);assert.equal(r.detected,false);
}));
