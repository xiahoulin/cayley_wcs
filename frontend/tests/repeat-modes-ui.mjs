import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {execFileSync} from 'node:child_process'
import {mkdir,writeFile} from 'node:fs/promises'
import path from 'node:path'
const require=createRequire(import.meta.url)
const {chromium}=require(process.env.CAYLEY_BROWSER_MODULE_DIR?path.join(process.env.CAYLEY_BROWSER_MODULE_DIR,'playwright'):'playwright')
const url=process.env.CAYLEY_UI_URL,out=process.env.CAYLEY_UI_OUTPUT
assert(url==='http://127.0.0.1:5199'&&out,'Requires the isolated repeat-mode lab')
const container=JSON.parse(execFileSync('docker',['inspect','wcs-repeat-frontend'],{encoding:'utf8'}))[0]
assert.equal(container.Config.Labels['com.cayleywcs.task'],'TASK-20261113-BE561B98')
assert(process.env.WCS_TEST_USERNAME&&process.env.WCS_TEST_PASSWORD)
await mkdir(out,{recursive:true})
const browser=await chromium.launch({channel:'msedge',headless:true})
const page=await browser.newPage({viewport:{width:1440,height:1100}})
const checks=[],errors=[],programs=[],runs=[];let saves=0,token
const check=(name,ok)=>{assert(ok,name);checks.push(name);console.log('PASS',name)}
page.on('pageerror',e=>errors.push(e.message))
page.on('request',r=>{if(r.url().endsWith('/program/save'))saves++})
const api=async(endpoint,body={})=>{
  const response=await page.request.post(url+'/api'+endpoint,{data:body,headers:token?{Authorization:'Bearer '+token}:{}})
  const result=await response.json();assert(result.isSuccess,result.errorMessage);return result.data
}
async function posted(endpoint,action){const [response]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(endpoint)&&r.request().method()==='POST'),action()]);const body=await response.json();assert(body.isSuccess,body.errorMessage);return body.data}
async function save(){const result=await posted('/program/save',()=>page.getByRole('button',{name:/^保存/}).click());await page.getByRole('status').filter({hasText:'程序已保存'}).waitFor();return result}
async function open(program){await page.locator('.page > .toolbar select').selectOption(String(program.id));await page.locator('button.tree').filter({hasText:'REPEAT'}).first().click()}
async function until(id,predicate){for(let i=0;i<100;i++){const row=await api('/program/detail',{runId:id});if(predicate(row))return row;assert(!row.finished_at,JSON.stringify({state:row.state,code:row.error_code,message:row.message}));await page.waitForTimeout(100)}throw Error('Expected runtime state was not reached')}
const count=row=>Number(row.parameters?.round||0)
try{
  token=(await api('/login',{user_name:process.env.WCS_TEST_USERNAME,password:process.env.WCS_TEST_PASSWORD})).access_token
  await page.goto(url+'/#/login')
  await page.locator('input[autocomplete="username"]').fill(process.env.WCS_TEST_USERNAME)
  await page.locator('input[type="password"]').fill(process.env.WCS_TEST_PASSWORD)
  await page.getByRole('button',{name:'登 录',exact:true}).click()
  await page.getByRole('link',{name:'任务编排',exact:true}).click()
  await page.getByLabel('程序名称').fill('REPEAT_UI_'+Date.now())
  const nodeType=page.locator('.grid > section').first().locator('select').first()
  const placement=page.locator('.grid > section').first().locator('select').nth(1)
  await nodeType.selectOption('REPEAT');await page.getByRole('button',{name:'添加节点',exact:true}).click()
  check('REPEAT offers exactly forever and count choices',(await page.getByLabel('重复方式').locator('option').allTextContents()).join('|')==='一直重复|重复几次')
  check('New REPEAT defaults to one pass',await page.getByLabel('重复次数').inputValue()==='1')
  check('REPEAT no longer asks for an UNTIL expression',!await page.getByLabel('JS 条件',{exact:true}).count()&&!(await page.locator('.fields').innerText()).includes('UNTIL'))
  await page.getByLabel('重复次数').fill('3')
  await nodeType.selectOption('SET');await placement.selectOption('child');await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.getByLabel('目标',{exact:true}).fill('task.round');await page.getByLabel('值',{exact:true}).fill('=(task.round || 0) + 1')
  await placement.selectOption('root');await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.getByLabel('目标',{exact:true}).fill('task.after');await page.getByLabel('值',{exact:true}).fill('true')
  const program=await save();programs.push(program.id)
  check('Save persists a numeric count and nested body',program.definition.nodes[0].repeatMode==='count'&&program.definition.nodes[0].repeatCount===3&&program.definition.nodes[0].children.length===1&&!('condition' in program.definition.nodes[0]))
  await open(program);check('Saved count reopens as 3',await page.getByLabel('重复次数').inputValue()==='3')
  await page.screenshot({path:path.join(out,'repeat-count.png'),fullPage:true})
  const finite=await posted('/program/start',()=>page.getByRole('button',{name:'开始任务',exact:true}).click());runs.push(finite.id)
  const done=await until(finite.id,r=>r.finished_at)
  check('Docker runtime executes exactly 3 passes then the next node',done.state==='completed'&&count(done)===3&&done.parameters.after===true&&done.events.filter(e=>e.event_type==='iteration').length===3)
  await page.getByLabel('重复方式').selectOption('forever')
  check('Forever hides the count field',await page.getByLabel('重复次数').count()===0)
  const infiniteProgram=await save();await open(infiniteProgram)
  check('Forever persists and reopens',await page.getByLabel('重复方式').inputValue()==='forever'&&!('condition' in infiniteProgram.definition.nodes[0]))
  const infinite=await posted('/program/start',()=>page.getByRole('button',{name:'开始任务',exact:true}).click());runs.push(infinite.id)
  await until(infinite.id,r=>count(r)>=3)
  await page.getByRole('button',{name:'暂停',exact:true}).click();const paused=await until(infinite.id,r=>r.state==='paused')
  await page.waitForTimeout(350);check('Forever pauses without losing its count',count(await api('/program/detail',{runId:infinite.id}))===count(paused))
  await page.locator('strong').filter({hasText:/^已暂停$/}).waitFor()
  await page.screenshot({path:path.join(out,'repeat-forever-paused.png'),fullPage:true})
  await page.getByRole('button',{name:'恢复',exact:true}).click();await until(infinite.id,r=>count(r)>count(paused))
  await page.getByRole('button',{name:'停止',exact:true}).click();const stopped=await until(infinite.id,r=>r.finished_at)
  check('Forever resumes then stops without running following nodes',stopped.state==='cancelled'&&!('after' in stopped.parameters))
  await page.getByLabel('重复方式').selectOption('count')
  const savedBeforeInvalid=saves
  for(const invalid of ['0','-1','1.5','']){
    await page.getByLabel('重复次数').fill(invalid);await page.getByRole('button',{name:/^保存/}).click()
    await page.getByRole('alert').filter({hasText:'重复次数必须'}).waitFor()
  }
  check('Zero, negative, fractional and empty counts are rejected before saving',saves===savedBeforeInvalid)
  const legacy=[]
  for(const condition of ['true','false','task.round >= 2']){
    const p=await api('/program/save',{name:'REPEAT_LEGACY_'+condition,definition:{nodes:[{id:'legacy',type:'REPEAT',condition,children:[{id:'inc',type:'SET',target:'task.round',value:{expr:'(task.round || 0) + 1'}}]}]}})
    legacy.push(p);programs.push(p.id)
  }
  await page.reload();await page.getByLabel('程序名称').waitFor()
  await open(legacy[0]);check('Legacy UNTIL true displays one pass',await page.getByLabel('重复方式').inputValue()==='count'&&await page.getByLabel('重复次数').inputValue()==='1')
  await open(legacy[1]);check('Legacy UNTIL false displays forever',await page.getByLabel('重复方式').inputValue()==='forever')
  await open(legacy[2]);check('Custom legacy conditions remain visible without silently changing behavior',await page.getByLabel('重复方式').inputValue()===''&&(await page.locator('.fields').innerText()).includes('task.round >= 2'))
  const unchanged=await save();check('Saving a legacy condition preserves it',unchanged.definition.nodes[0].condition==='task.round >= 2'&&!unchanged.definition.nodes[0].repeatMode)
  const oldRun=await api('/program/start',{programId:unchanged.id,requestId:crypto.randomUUID()});runs.push(oldRun.id)
  const oldDone=await until(oldRun.id,r=>r.finished_at);check('Legacy custom UNTIL still executes its original semantics',oldDone.state==='completed'&&count(oldDone)===2)
  await open(unchanged);await page.getByLabel('重复方式').selectOption('count');await page.getByLabel('重复次数').fill('2')
  const converted=await save();check('Choosing a new mode removes the legacy condition',converted.definition.nodes[0].repeatMode==='count'&&converted.definition.nodes[0].repeatCount===2&&!('condition' in converted.definition.nodes[0]))
  check('No browser runtime errors',errors.length===0)
  await writeFile(path.join(out,'result.json'),JSON.stringify({result:'PASS',checks,errors,programs,runs},null,2))
}finally{
  for(const id of runs){const row=await api('/program/detail',{runId:id});if(!row.finished_at){await api('/program/control',{runId:id,action:'stop'});await until(id,r=>r.finished_at)}}
  await browser.close()
}
