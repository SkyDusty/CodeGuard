// 每组启动真实服务并通过既有 eval/run.mjs 调用 M5 API；凭证只从环境继承。
import {spawn} from 'node:child_process';
import {mkdirSync,existsSync,readFileSync,writeFileSync,openSync,closeSync} from 'node:fs';
import {resolve,join} from 'node:path';
import {randomUUID,createHash} from 'node:crypto';
const root=resolve('.');
const java=process.env.CODEGUARD_JAVA ?? 'C:/Users/skydusty/AppData/Local/CodeGuard/jdk17/jdk-17.0.21.0.2+1/bin/java.exe';
const phase=process.argv[2] ?? 'pilot';
if(!['pilot','remaining'].includes(phase))throw Error('phase must be pilot or remaining');
if(!process.env.DASHSCOPE_API_KEY)throw Error('missing model key');
const dir=resolve(process.argv[3] ?? `eval/contract/results/${phase}-${Date.now()}`);
if(existsSync(dir))throw Error('use a new output directory');
mkdirSync(dir,{recursive:true});
// 正式新案例运行前固定本地策略、工具与标签；冻结后不再据这些结果调提示。
if(phase==='remaining') {
 const paths=['agent-runtime/src/review-prompt.ts','agent-runtime/src/review-tools.ts','eval/contract/cases.json','eval/contract/labels.json','eval/contract/fixtures.bundle'];
 writeFileSync(join(dir,'freeze.json'),JSON.stringify({at:new Date().toISOString(),note:'C03 is a development case; new fixtures are Codex-authored, not blind evaluation.',
  hashes:Object.fromEntries(paths.map(p=>[p,createHash('sha256').update(readFileSync(p)).digest('hex')]))},null,2));
}
const token=randomUUID();const port=18085;
const steps=phase==='pilot' ? [['m6-v1','C03'],['contract-v1','C03']] : [
  ['m6-v1','C03'],['contract-v1','C03'],['m6-v1','C03'],['contract-v1','C03'],
  ['m6-v1','C07,C08,C09,C10'],['contract-v1','C07,C08,C09,C10'],
  ['contract-v1','C01,C02,C04,C05,C06'],
];
const summary=[];
writeFileSync(join(dir,'planned.json'),JSON.stringify(steps.map(([strategy,cases],i)=>({strategy,cases,group:join(dir,`${i+1}-${strategy}`)})),null,2));
for(let index=0;index<steps.length;index++){
 const [strategy,cases]=steps[index];const group=join(dir,`${index+1}-${strategy}`);mkdirSync(group);
 const data=join(group,'data');const env={...process.env,CODEGUARD_LOCAL_TOKEN:token,CODEGUARD_PORT:String(port),
  CODEGUARD_EVIDENCE_DIR:data,CODEGUARD_RUNTIME_DIR:join(root,'agent-runtime'),CODEGUARD_REVIEW_STRATEGY:strategy,
  CODEGUARD_M4_ENABLED:'false',CODEGUARD_REPO_PATH:'',CODEGUARD_CONTEXT_MODE:'AST',
  CODEGUARD_MAX_MODEL_REQUESTS:'16',CODEGUARD_MAX_TOOL_CALLS:'24',CODEGUARD_TASK_TIMEOUT_SECONDS:'240'};
 const fd=openSync(join(group,'service.log'),'w');
 const launch=process.env.CODEGUARD_JAVA_CLASSPATH
  ? ['-cp',process.env.CODEGUARD_JAVA_CLASSPATH,'io.codeguard.CodeGuardApplication']
  : ['-jar','backend/target/codeguard-backend-1.0.0.jar'];
 const service=spawn(java,launch,{cwd:root,env,stdio:['ignore',fd,fd],windowsHide:true});
 closeSync(fd);
 try {
  let ready=false;
  for(let i=0;i<80;i++){
   if(service.exitCode!==null)throw Error('service exited; inspect service.log');
   try{const r=await fetch(`http://127.0.0.1:${port}/reviews/00000000-0000-0000-0000-000000000000`,{headers:{Authorization:`Bearer ${token}`},signal:AbortSignal.timeout(1000)});if(r.status===404){ready=true;break;}}
   catch{}
   await new Promise(r=>setTimeout(r,250));
  }
  if(!ready)throw Error('service startup timeout');
  const args=['eval/run.mjs','--mode','agent','--variant','AST','--strategy',strategy,'--cases',cases,
   '--data-dir',data,'--port',String(port),'--out',join(group,'runs')];
  if(cases.startsWith('C07'))args.push('--cases-file','eval/contract/cases.json');
  console.log(`START ${strategy} ${cases}`);
  const child=spawn(process.execPath,args,{cwd:root,env,stdio:'inherit',windowsHide:true});
  const code=await new Promise(r=>child.on('exit',r));
  summary.push({strategy,cases,group,exitCode:code});
  writeFileSync(join(dir,'execution.json'),JSON.stringify(summary,null,2));
  if(code!==0)console.log('Group failed; retained its failure records and continuing planned groups.');
 }finally{
  service.kill();await new Promise(r=>service.exitCode!==null?r():service.once('exit',r));
 }
}
console.log(`DONE ${dir}`);
if(summary.some(r=>r.exitCode!==0))process.exitCode=1;
