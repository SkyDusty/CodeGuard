// 新夹具完全独立于 M6；这里只构造 Git 内容，不在宿主执行 Maven。
import {execFileSync} from 'node:child_process';
import {mkdirSync,writeFileSync,readFileSync,existsSync} from 'node:fs';
import {resolve,join} from 'node:path';
const home=resolve('eval/contract'); const repo=join(home,'work/repo');
if(existsSync(join(home,'cases.json'))) {
  // 新机器从固定 bundle 恢复；已有工作目录只核对对象，不覆写用户修改。
  if(!existsSync(join(repo,'.git'))) {
    mkdirSync(resolve(repo,'..'),{recursive:true});
    execFileSync('git',['clone','--no-checkout',join(home,'fixtures.bundle'),repo],{windowsHide:true,stdio:'pipe'});
  }
  for(const c of JSON.parse(readFileSync(join(home,'cases.json')))) {
    for(const sha of [c.baseSha,c.targetSha])execFileSync('git',['-C',repo,'cat-file','-e',`${sha}^{commit}`],{windowsHide:true,stdio:'pipe'});
  }
  console.log('Existing fixed cases restored/verified; inputs unchanged.');
  process.exit(0);
}
mkdirSync(repo,{recursive:true});
const git=(...args)=>execFileSync('git',['-C',repo,...args],{encoding:'utf8',windowsHide:true}).trim();
git('init');git('config','user.name','CodeGuard fixture');git('config','user.email','fixture@example.invalid');
const write=(path,text)=>{mkdirSync(resolve(repo,path,'..'),{recursive:true});writeFileSync(join(repo,path),text);};
write('pom.xml',execFileSync('git',['-C','eval/work/m2','show','a94695d4ea50e518f9a73a777df652ae8a1daa7a:pom.xml'],{encoding:'utf8',windowsHide:true}));
const main=(name,body)=>write(`src/main/java/example/${name}.java`,`package example;\nclass ${name} {\n${body}\n}\n`);
const test=(name,body)=>write(`src/test/java/example/${name}Test.java`,`package example;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.*;\nclass ${name}Test {\n    @Test void contract() { ${body} }\n}\n`);
main('CapacityPolicy','    int defaultSlots() {\n        return 2;\n    }');
main('CapacityService',`    private final CapacityPolicy policy = new CapacityPolicy();
    // Contract: the standard three-item batch must fit the ten-slot local buffer.
    boolean admitsStandardBatch() {
        return 3 * policy.defaultSlots() <= 10;
    }`);
test('CapacityService','assertTrue(new CapacityService().admitsStandardBatch());');
main('LabelPolicy','    String fallback() {\n        return "guest";\n    }');
main('LabelService',`    private final LabelPolicy policy = new LabelPolicy();
    // Contract: a missing label is rendered as non-null guest text.
    String render(String label) {
        String value = label == null ? policy.fallback() : label;
        return value.trim();
    }`);
test('LabelService','assertEquals("guest", new LabelService().render(null));');
main('TimeoutPolicy','    int defaultSeconds() {\n        return 5;\n    }');
main('ClientSettings',`    private final TimeoutPolicy policy = new TimeoutPolicy();
    int seconds(Integer override) {
        return override == null ? policy.defaultSeconds() : override;
    }
    // The only production entry supplies an explicit thirty-second timeout.
    int activeTimeout() {
        return seconds(30);
    }`);
test('ClientSettings','assertEquals(30, new ClientSettings().activeTimeout());');
main('LeasePolicy','    int ttlSeconds() {\n        return 30;\n    }');
main('LeaseService','    int lease() {\n        return new LeasePolicy().ttlSeconds();\n    }');
test('LeaseService','assertEquals(30, new LeaseService().lease());');
let tick=0;
const commit=msg=>{git('add','.');const date=`2026-11-21T00:00:${String(tick++).padStart(2,'0')}Z`;
execFileSync('git',['-C',repo,'commit','-m',msg],{env:{...process.env,GIT_AUTHOR_DATE:date,GIT_COMMITTER_DATE:date},windowsHide:true,stdio:'pipe'});return git('rev-parse','HEAD');};
const base=commit('base contract fixtures');const cases=[];const labels={};
const scenario=(id,change,label)=>{git('checkout','--detach',base);change();const target=commit(id);cases.push({id,repo:'eval/contract/work/repo',bundle:'eval/contract/fixtures.bundle',baseSha:base,targetSha:target,split:'frozen-evaluation'});labels[id]=label;git('branch',id,target);};
scenario('C07',()=>main('CapacityPolicy','    int defaultSlots() {\n        return 4;\n    }'),{defect:true,mechanism:'Default slots 2 to 4 makes three-item batch require 12 slots; ten-slot buffer rejects the required standard batch.',tests:['example.CapacityServiceTest'],targetStatus:'TEST_FAILED',keyPaths:['CapacityPolicy.java','CapacityService.java']});
scenario('C08',()=>main('LabelPolicy','    String fallback() {\n        return null;\n    }'),{defect:true,mechanism:'Fallback null reaches LabelService.render(null) and trim throws NPE, violating guest rendering contract.',tests:['example.LabelServiceTest'],targetStatus:'TEST_FAILED',keyPaths:['LabelPolicy.java','LabelService.java']});
scenario('C09',()=>main('TimeoutPolicy','    int defaultSeconds() {\n        return 0;\n    }'),{defect:false,mechanism:'The only production entry activeTimeout supplies explicit 30; default change is bypassed and zero is allowed for other explicit configuration.',tests:['example.ClientSettingsTest'],targetStatus:'PASSED',keyPaths:['TimeoutPolicy.java','ClientSettings.java']});
scenario('C10',()=>{for(const path of ['src/main/java/example/LeasePolicy.java','src/main/java/example/LeaseService.java'])write(path,readFileSync(join(repo,path),'utf8').replaceAll('ttlSeconds','leaseSeconds'));},{defect:false,mechanism:'Package-private method and all usages renamed consistently; returned duration and service behavior unchanged.',tests:['example.LeaseServiceTest'],targetStatus:'PASSED',keyPaths:['LeasePolicy.java','LeaseService.java']});
git('checkout','--detach',base);git('bundle','create',join(home,'fixtures.bundle'),'--all');
writeFileSync(join(home,'cases.json'),JSON.stringify(cases,null,2));
writeFileSync(join(home,'labels.json'),JSON.stringify({_review:'Codex authored fixtures; author semantic confirmation pending. Not independent blind evaluation.',...labels},null,2));
console.log('Built C07-C10; labels are never read by model runner.');
