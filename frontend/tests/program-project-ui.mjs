import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {execFileSync} from 'node:child_process'
import {mkdir,writeFile,readFile} from 'node:fs/promises'
import path from 'node:path'
const require=createRequire(import.meta.url)
const {chromium}=require(path.join(process.env.CAYLEY_BROWSER_MODULE_DIR,'playwright'))
const url=process.env.CAYLEY_UI_URL,out=process.env.CAYLEY_UI_OUTPUT
assert.equal(url,'http://127.0.0.1:5200');assert(out)
const container=JSON.parse(execFileSync('docker',['inspect','wcs-project-frontend'],{encoding:'utf8'}))[0]
assert.equal(container.Config.Labels['com.cayleywcs.task'],'TASK-20261113-7B789284')
await mkdir(out,{recursive:true})
const browser=await chromium.launch({channel:'msedge',headless:true})
const page=await browser.newPage({viewport:{width:1520,height:1150}})
const checks=[],errors=[],runs=[],programs=[];let token
const check=(name,value)=>{assert(value,name);checks.push(name);console.log('PASS',name)}
page.on('pageerror',e=>errors.push(e.message))
const api=async(endpoint,body={})=>{const r=await page.request.post(url+'/api'+endpoint,{data:body,headers:token?{Authorization:'Bearer '+token}:{}});const data=await r.json();assert(data.isSuccess,data.errorMessage);return data.data}
async function posted(endpoint,action){const [r]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(endpoint)&&r.request().method()==='POST'),action()]);const body=await r.json();assert(body.isSuccess,body.errorMessage);return body.data}
async function until(id,predicate){for(let i=0;i<180;i++){const r=await api('/program/detail',{runId:id});if(predicate(r))return r;assert(!r.finished_at,JSON.stringify({state:r.state,code:r.error_code,message:r.message}));await page.waitForTimeout(100)}throw Error('Expected runtime state not reached')}
const tree=page.getByRole('tree',{name:'程序步骤'})
const label=s=>tree.locator('.node').filter({has:page.locator('.node-label').filter({hasText:new RegExp('^'+s+'$')})})
async function draft(type,name){await page.getByLabel('节点类型',{exact:true}).selectOption(type);await page.getByLabel('节点名称',{exact:true}).fill(name)}
async function add(){await page.getByRole('button',{name:'添加节点',exact:true}).click()}
async function save(){const p=await posted('/program/save',()=>page.getByRole('button',{name:/^保存/}).click());await page.getByRole('status').filter({hasText:'工程已保存'}).waitFor();return p}
async function choose(p){await page.getByLabel('打开程序',{exact:true}).selectOption(p.id);await tree.locator('.tree-row').first().waitFor()}
try {
  token=(await api('/login',{user_name:process.env.WCS_TEST_USERNAME,password:process.env.WCS_TEST_PASSWORD})).access_token
  await page.goto(url+'/#/login');await page.locator('input[autocomplete="username"]').fill(process.env.WCS_TEST_USERNAME);await page.locator('input[type="password"]').fill(process.env.WCS_TEST_PASSWORD)
  await page.getByRole('button',{name:'登 录',exact:true}).click();await page.getByRole('link',{name:'任务编排',exact:true}).click()
  check('Only the main program tree is displayed',await page.getByRole('tree').count()===1)
  const initial=await page.locator('.page').innerText()
  check('Runtime instance list, override input and duplicate event region are removed',!['运行实例','本次任务参数覆盖','运行事件及协议返回值'].some(text=>initial.includes(text))&&await page.getByLabel('运行参数 JSON').count()===0)
  check('Project controls are above left tree and right editor',await page.evaluate(()=>{const a=document.querySelector('.project-bar').getBoundingClientRect(),t=document.querySelector('.tree-panel').getBoundingClientRect(),e=document.querySelector('.editor-panel').getBoundingClientRect();return a.bottom<=t.top&&t.right<e.left&&Math.abs(t.top-e.top)<2}))
  const choices=await page.getByLabel('打开程序').locator('option').allTextContents()
  check('Program chooser distinguishes legacy duplicate names by their project paths',new Set(choices).size===choices.length)
  const name='PROJECT_UI_'+Date.now(),folder='工程验收_'+Date.now()
  await page.getByLabel('程序名称',{exact:true}).fill(name)
  await page.getByLabel('选择保存目录').click();await page.getByLabel('新目录名称').fill(folder);await page.getByRole('button',{name:'新建目录',exact:true}).click()
  await page.getByRole('button',{name:'▸ '+folder,exact:true}).click();await page.getByRole('button',{name:'保存在此目录',exact:true}).click()
  check('Save directory is chosen inside the container project root',(await page.getByLabel('选择保存目录').innerText()).includes(folder))
  await draft('REPEAT','搬运循环');await page.getByLabel('重复次数').fill('3');await add()
  await label('搬运循环').click();await draft('SET','轮次计数');await page.getByLabel('目标',{exact:true}).fill('task.round');await page.getByLabel('值',{exact:true}).fill('=(task.round || 0) + 1');await page.getByLabel('插入位置').selectOption('child');await add()
  await label('搬运循环').click();await draft('WAIT','轮内等待');await page.getByLabel('等待毫秒').fill('500');await add()
  await draft('SET','完成标记');await page.getByLabel('目标',{exact:true}).fill('task.after');await page.getByLabel('值',{exact:true}).fill('true');await page.getByLabel('插入位置').selectOption('root');await add()
  check('Node fields are filled before insertion and children appear under their parent',await tree.locator('.tree-row').count()===4&&(await tree.locator('.tree-row').nth(1).getAttribute('aria-level'))==='2')
  let p=await save();programs.push(p.id)
  check('Save creates a named project without source versions',p.project_path===folder+'/'+name&&!('version'in p))
  let source=await api('/program/project',{programId:p.id})
  check('Generated JS and XML contain the same node identities',source.files['program.js'].includes('await wcs.step(')&&source.files['steps.xml'].includes('<WcsProject')&&p.definition.nodes.every(n=>source.files['program.js'].includes(n.id)&&source.files['steps.xml'].includes(n.id)))
  const disk=execFileSync('docker',['exec','wcs-project-backend','node','-e',"const fs=require('fs'),p=JSON.parse(process.argv[1]);process.stdout.write(JSON.stringify(Object.fromEntries(['program.js','steps.xml'].map(f=>[f,fs.readFileSync('/root/wcsdata/agv-script/'+p+'/'+f,'utf8')]))))",JSON.stringify(p.project_path)],{encoding:'utf8'})
  check('Actual persistent project files equal the saved source',JSON.stringify(JSON.parse(disk))===JSON.stringify(Object.fromEntries(['program.js','steps.xml'].map(k=>[k,source.files[k]]))))
  await page.getByRole('button',{name:'查看 JS',exact:true}).click();await page.getByLabel('生成的 JS 代码').waitFor()
  check('Generated executable JS can be viewed',await page.getByLabel('生成的 JS 代码').inputValue()===source.files['program.js'])
  await page.screenshot({path:path.join(out,'program-project-js.png'),fullPage:true});await page.getByRole('dialog',{name:'生成的 JS',exact:true}).getByRole('button',{name:'关闭',exact:true}).click()
  await page.reload();await page.getByLabel('打开程序').waitFor();await label('搬运循环').waitFor()
  check('Saved project reopens with its expanded step tree',await page.getByLabel('打开程序').inputValue()===p.id&&await tree.locator('.tree-row').count()===4)
  check('Program chooser no longer displays revision labels',!(await page.getByLabel('打开程序').locator('option:checked').innerText()).includes(' · v'))
  await page.screenshot({path:path.join(out,'program-project-layout.png'),fullPage:true})
  const finite=await posted('/program/start',()=>page.getByRole('button',{name:'运行程序',exact:true}).click());runs.push(finite.id)
  await tree.locator('.tree-row.current').first().waitFor()
  check('Current execution is highlighted on the original left tree',await page.locator('.tree-row.current').count()===1&&await tree.locator('.tree-row.current').count()===1)
  check('Editing is disabled while the frozen program runs',await page.getByLabel('节点类型').isDisabled()&&await page.getByRole('button',{name:'添加节点',exact:true}).isDisabled())
  const done=await until(finite.id,r=>r.finished_at)
  check('Generated JS executes three passes and then the following node',done.state==='completed'&&done.parameters.round===3&&done.parameters.after===true&&done.snapshot.sourceJs===source.files['program.js'])
  await page.locator('.run-row strong').filter({hasText:'已完成'}).waitFor()
  await label('搬运循环').click();await page.getByLabel('重复方式').selectOption('forever');p=await save()
  const forever=await posted('/program/start',()=>page.getByRole('button',{name:'运行程序',exact:true}).click());runs.push(forever.id)
  await until(forever.id,r=>(r.parameters.round||0)>=2);await page.getByRole('button',{name:'暂停',exact:true}).click();const paused=await until(forever.id,r=>r.state==='paused')
  await page.locator('.run-row strong').filter({hasText:'已暂停'}).waitFor();await page.waitForTimeout(400)
  check('Pause retains loop position and task parameters',(await api('/program/detail',{runId:forever.id})).parameters.round===paused.parameters.round)
  await page.screenshot({path:path.join(out,'program-project-running.png'),fullPage:true})
  await page.getByRole('button',{name:'恢复',exact:true}).click();await until(forever.id,r=>r.parameters.round>paused.parameters.round)
  await page.getByRole('button',{name:'停止',exact:true}).click();const stopped=await until(forever.id,r=>r.finished_at)
  check('Resume and stop work without starting following nodes',stopped.state==='cancelled'&&!('after'in stopped.parameters))
  await page.locator('.run-row strong').filter({hasText:'已停止'}).waitFor()
  const [download]=await Promise.all([page.waitForEvent('download'),page.getByRole('button',{name:'导出工程',exact:true}).click()]);const zip=path.join(out,'exported.zip');await download.saveAs(zip)
  check('Project ZIP can be exported',(await readFile(zip)).length>100)
  const copied=await posted('/program/import',()=>page.locator('input[type=file]').first().setInputFiles(zip));programs.push(copied.id);await page.getByRole('status').filter({hasText:'工程导入完成'}).waitFor()
  await page.waitForFunction(id=>document.querySelector('select[aria-label="打开程序"]').value===id,copied.id)
  check('ZIP import selects the copied project and restores the step tree',await page.getByLabel('打开程序').inputValue()===copied.id&&await tree.locator('.tree-row').count()===4&&copied.name!==p.name)
  const pair=await api('/program/project',{programId:copied.id}),dir=path.join(out,'folder-project');await mkdir(dir,{recursive:true})
  for(const [name,content]of Object.entries(pair.files))await writeFile(path.join(dir,name),content)
  const folderCopy=await posted('/program/import',()=>page.locator('input[webkitdirectory]').setInputFiles(dir));programs.push(folderCopy.id)
  await page.waitForFunction(id=>document.querySelector('select[aria-label="打开程序"]').value===id,folderCopy.id)
  await page.getByRole('status').filter({hasText:'工程导入完成'}).waitFor()
  check('Folder import restores paired JS/XML as a new project',folderCopy.id!==copied.id&&await page.getByLabel('打开程序').inputValue()===folderCopy.id)
  const original=await api('/program/project',{programId:p.id});check('Imports keep the original project unchanged',original.program.name===name&&original.program.definition.nodes[0].repeatMode==='forever')
  const child=await api('/program/save',{name:'DEPENDENCY_'+Date.now(),definition:{nodes:[{id:'answer',type:'SET',target:'task.answer',value:{expr:'task.input + task.offset'}},{id:'wait-child',type:'WAIT',label:'子程序等待',durationMs:1200}]}})
  await api('/program/parameter/save',{scopeId:child.id,name:'offset',type:'number',value:2,version:0})
  const main=await api('/program/save',{name:'CALL_PROJECT_'+Date.now(),definition:{nodes:[{id:'call',label:'引用子程序',type:'CALL',programId:child.id,inputs:{input:5},outputs:{answer:'task.answer'}}]}})
  const exported=await api('/program/export',{programId:main.id}),dependencyZip=path.join(out,'dependency.zip');await writeFile(dependencyZip,Buffer.from(exported.content,'base64'))
  const importedCall=await posted('/program/import',()=>page.locator('input[type=file]').first().setInputFiles(dependencyZip));programs.push(importedCall.id)
  await page.waitForFunction(id=>document.querySelector('select[aria-label="打开程序"]').value===id,importedCall.id)
  await page.getByRole('status').filter({hasText:'工程导入完成'}).waitFor()
  const call=await posted('/program/start',()=>page.getByRole('button',{name:'运行程序',exact:true}).click());runs.push(call.id)
  await tree.locator('.tree-row.current').filter({hasText:'子程序等待'}).waitFor()
  check('Referenced subprogram execution highlights its nested row in the same tree',await tree.locator('.tree-row.current').filter({hasText:'子程序等待'}).count()===1)
  const called=await until(call.id,r=>r.finished_at);check('Imported dependency uses its own copied default parameters',called.state==='completed'&&called.parameters.answer===7&&importedCall.definition.nodes[0].programId!==child.id)
  await page.locator('.run-row strong').filter({hasText:'已完成'}).waitFor()
  await page.setViewportSize({width:1024,height:900});check('Layout fits a 1024px viewport without horizontal overflow',await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth));await page.setViewportSize({width:1520,height:1150})
  check('No browser runtime errors',errors.length===0)
  await writeFile(path.join(out,'result.json'),JSON.stringify({result:'PASS',checks,errors,programs,runs},null,2))
} finally {
  for(const id of runs){const row=await api('/program/detail',{runId:id});if(!row.finished_at){await api('/program/control',{runId:id,action:'stop'});await until(id,r=>r.finished_at)}}
  await browser.close()
}
