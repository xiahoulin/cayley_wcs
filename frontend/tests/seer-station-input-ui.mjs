import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {mkdir,writeFile} from 'node:fs/promises'
import path from 'node:path'
const require=createRequire(import.meta.url)
const {chromium}=require(process.env.CAYLEY_BROWSER_MODULE_DIR?path.join(process.env.CAYLEY_BROWSER_MODULE_DIR,'playwright'):'playwright')
const url=process.env.CAYLEY_UI_URL||'http://127.0.0.1:5198'
const appId=Number(process.env.WCS_TEST_SEER_APP_ID)
assert(Number.isSafeInteger(appId)&&appId>0,'WCS_TEST_SEER_APP_ID is required')
assert(process.env.WCS_TEST_USERNAME&&process.env.WCS_TEST_PASSWORD,'Login environment variables are required')
const out=process.env.CAYLEY_UI_OUTPUT||path.resolve('../.logs/seer-station-ui')
await mkdir(out,{recursive:true})
const checks=[],errors=[],blocked=[],saved=[]
let fixture
const check=(name,condition)=>{assert(condition,name);checks.push(name);console.log('PASS',name)}
const browser=await chromium.launch({channel:process.env.CAYLEY_BROWSER_CHANNEL||'msedge',headless:true})
const page=await browser.newPage({viewport:{width:1440,height:1200}})
page.on('pageerror',e=>errors.push(e.message))
const reads=new Set(['/login','/program/list','/program/protocols','/program/runs','/program/detail','/connection/status','/alarm/active','/dashboard/devices','/monitor/ws-ticket'])
await page.route('**/api/**',async route=>{
  const endpoint=new URL(route.request().url()).pathname.replace(/^\/api/,'')
  // Save/reopen is verified in this browser's memory. No program mutation reaches WCS.
  if(endpoint==='/program/save'){
    const body=route.request().postDataJSON();saved.push(structuredClone(body))
    fixture={...body,id:'station-input-ui-fixture',version:(fixture?.version||0)+1}
    await route.fulfill({json:{isSuccess:true,code:0,data:fixture}});return
  }
  if(endpoint==='/program/list'){
    const response=await route.fetch(),body=await response.json()
    if(fixture)body.data.push(fixture)
    await route.fulfill({response,json:body});return
  }
  if(route.request().method()==='POST'&&!reads.has(endpoint)){blocked.push(endpoint);await route.abort();return}
  await route.continue()
})
async function save(){
  const loaded=page.waitForResponse(r=>r.url().endsWith('/program/list')&&r.request().method()==='POST')
  await page.getByRole('button',{name:'保存 *',exact:true}).click();await loaded
  await page.getByRole('status').filter({hasText:'程序已保存'}).waitFor()
  return saved.at(-1).definition.nodes[0]
}
async function reopen(){
  await page.locator('.page > .toolbar select').selectOption('station-input-ui-fixture')
  await page.locator('button.tree').filter({hasText:'PROTOCOL'}).first().click()
}
try{
  await page.goto(url+'/#/login')
  await page.locator('input[autocomplete="username"]').fill(process.env.WCS_TEST_USERNAME)
  await page.locator('input[type="password"]').fill(process.env.WCS_TEST_PASSWORD)
  await page.getByRole('button',{name:'登 录',exact:true}).click()
  await page.getByRole('link',{name:'任务编排',exact:true}).click()
  await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.getByLabel('应用',{exact:true}).selectOption(String(appId))
  const protocol=page.getByLabel('独立协议',{exact:true})
  const option=await protocol.locator('option').evaluateAll(nodes=>nodes.find(n=>n.textContent.includes('(3051)')).value)
  await protocol.selectOption(option)
  await page.getByLabel('目标站点',{exact:true}).fill('AP0')
  await page.getByLabel('映射 ret_code',{exact:true}).fill('task.navCode')
  await page.getByLabel('映射 arrived',{exact:true}).fill('task.arrived')
  await page.getByLabel('映射 current_station',{exact:true}).fill('task.currentStation')
  await page.locator('.grid > section').first().locator('select').first().selectOption('WAIT')
  await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.locator('button.tree').filter({hasText:'PROTOCOL'}).first().click()
  check('Switching nodes retains direct AP0 without requiring JSON quotes',await page.getByLabel('目标站点',{exact:true}).inputValue()==='AP0')
  const first=await save()
  check('Save submits AP0 as a station string',first.inputs.nav_station==='AP0'&&typeof first.inputs.nav_station==='string')
  if(first.outputs.ret_code!=='task.navCode'||first.completionOutputs.arrived!=='task.arrived'||first.completionOutputs.current_station!=='task.currentStation')console.log(JSON.stringify({outputs:first.outputs,completionOutputs:first.completionOutputs}))
  check('Native and completion output targets remain separate',first.outputs.ret_code==='task.navCode'&&first.completionOutputs.arrived==='task.arrived'&&first.completionOutputs.current_station==='task.currentStation')
  await reopen()
  check('Reopening saved input displays AP0 directly',await page.getByLabel('目标站点',{exact:true}).inputValue()==='AP0')
  const help=await page.locator('.fields').innerText()
  check('Help explains automatic task parameters, declared shared system parameters and success-only assignment',help.includes('自动创建本次运行参数')&&help.includes('同名、类型匹配')&&help.includes('只在节点成功完成后写入')&&help.includes('CALL 输入/输出映射'))
  await page.locator('.main .content').evaluate(n=>n.scrollTop=0)
  await page.screenshot({path:path.join(out,'station-and-output-help.png'),fullPage:true})
  for(const [text,expected] of [['=task.station',{expr:'task.station'}],['"AP0"','AP0'],['123','123'],['中文站点','中文站点']]){
    await page.getByLabel('目标站点',{exact:true}).fill(text)
    const node=await save();assert.deepEqual(node.inputs.nav_station,expected)
    check('Input preserves '+(text.startsWith('=')?'parameter expressions':text==='"AP0"'?'previous quoted-string syntax':text==='123'?'numeric station IDs as strings':'Unicode station names'),true)
    await reopen()
    const display=await page.getByLabel('目标站点',{exact:true}).inputValue()
    check('Reopened input preserves '+text,display===(typeof expected==='string'?expected:'='+expected.expr))
  }
  check('No browser errors, backend saves or movement requests',errors.length===0&&blocked.length===0)
  await writeFile(path.join(out,'result.json'),JSON.stringify({result:'PASS',checks,errors,blocked,interceptedSaves:saved.length,backendProgramWrites:0,physicalCommandsSent:0},null,2))
}finally{await browser.close()}
