import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {mkdir,writeFile} from 'node:fs/promises'
import path from 'node:path'
const require=createRequire(import.meta.url)
const {chromium}=require(process.env.CAYLEY_BROWSER_MODULE_DIR?path.join(process.env.CAYLEY_BROWSER_MODULE_DIR,'playwright'):'playwright')
const url=process.env.CAYLEY_UI_URL||'http://127.0.0.1:5186'
const appId=Number(process.env.WCS_TEST_SEER_APP_ID)
assert(Number.isSafeInteger(appId)&&appId>0,'WCS_TEST_SEER_APP_ID is required')
assert(process.env.WCS_TEST_USERNAME&&process.env.WCS_TEST_PASSWORD,'Login environment variables are required')
const out=process.env.CAYLEY_UI_OUTPUT||path.resolve('../.logs/seer-independent-ui')
await mkdir(out,{recursive:true})
const checks=[],errors=[],blocked=[]
const check=(name,condition)=>{assert(condition,name);checks.push(name);console.log('PASS',name)}
const browser=await chromium.launch({channel:process.env.CAYLEY_BROWSER_CHANNEL||'msedge',headless:true})
const page=await browser.newPage({viewport:{width:1440,height:1100}})
page.on('pageerror',e=>errors.push(e.message))
// This verification edits an unsaved node only; reject all save/start/device-control requests.
const reads=new Set(['/login','/program/list','/program/protocols','/program/runs','/program/detail',
  '/protocol/all','/protocol/list','/protocol/templates','/protocol/revisions','/protocol/point/list',
  '/application/all','/dict/item/list-by-type','/dict/type/list','/protocol/type/options','/application/adapter/options',
  '/connection/status','/alarm/active','/dashboard/devices','/monitor/ws-ticket'])
await page.route('**/api/**',async route=>{
  const endpoint=new URL(route.request().url()).pathname.replace(/^\/api/,'')
  if(route.request().method()==='POST'&&!reads.has(endpoint)){blocked.push(endpoint);await route.abort();return}
  await route.continue()
})
try{
  await page.goto(url+'/#/login')
  await page.locator('input[autocomplete="username"]').fill(process.env.WCS_TEST_USERNAME)
  await page.locator('input[type="password"]').fill(process.env.WCS_TEST_PASSWORD)
  await page.getByRole('button',{name:'登 录',exact:true}).click()
  await page.getByRole('link',{name:'任务编排',exact:true}).click()
  await page.getByRole('button',{name:'添加节点',exact:true}).click()
  check('Independent protocol selector waits for application',await page.getByLabel('独立协议',{exact:true}).isDisabled())
  await page.getByLabel('应用',{exact:true}).selectOption(String(appId))
  const selector=page.getByLabel('独立协议',{exact:true})
  const options=await selector.locator('option').evaluateAll(nodes=>nodes.filter(n=>!n.value.endsWith(':undefined')).map(n=>({value:n.value,text:n.textContent,disabled:n.disabled})))
  check('Selected SEER application exposes exactly four independent protocols',options.length===4&&options.every(o=>o.value.startsWith(appId+':')&&!o.disabled))
  for(const api of [3051,1020,1004,1005]){
    const option=options.find(o=>o.text.includes('('+api+')'));assert(option,'Missing '+api)
    await selector.selectOption(option.value)
    const fields=page.locator('.fields')
    const text=await fields.innerText()
    check('API '+api+' has a single execution meaning',await page.getByLabel('操作',{exact:true}).count()===0)
    if(api===3051){
      check('Navigation exposes only its native acknowledgement and separate WCS completion information',await fields.getByLabel('目标站点',{exact:true}).count()===1&&text.includes('ret_code')&&text.includes('err_msg')&&text.includes('节点完成信息（WCS 判定）')&&!text.includes('loc_x')&&!text.includes('speed_vx')&&!text.includes('nav_task_status'))
      check('Navigation completion is explicitly distinct from native response',text.includes('不属于 3051 原生协议响应'))
      await fields.screenshot({path:path.join(out,'navigation-node.png')})
    }else{
      check('Query '+api+' exposes only its own state fields',text.includes('loc_x')===(api===1004)&&text.includes('speed_vx')===(api===1005)&&text.includes('nav_task_status')===(api===1020)&&!text.includes('nav_station')&&!text.includes('节点完成信息（WCS 判定）'))
      await fields.screenshot({path:path.join(out,'query-'+api+'.png')})
    }
  }
  check('Unsaved node cannot start a task',await page.getByRole('button',{name:'开始任务',exact:true}).isDisabled())
  await page.getByRole('link',{name:'协议管理',exact:true}).click()
  const history=page.getByLabel('显示已拆分的历史组合协议',{exact:true});await history.waitFor()
  await page.getByLabel('所属应用',{exact:true}).selectOption(String(appId))
  check('Historical combined protocols hidden by default',!(await history.isChecked())&&await page.locator('tbody tr').filter({hasText:'AGV_POINTS_23'}).count()===0)
  await history.check()
  await page.locator('tbody tr').filter({hasText:'AGV_POINTS_23_DRAFT_602030fe'}).waitFor()
  check('Historical combined protocols remain accessible',await page.locator('tbody tr').filter({hasText:'AGV_POINTS_23'}).count()===2&&await page.locator('tbody tr').filter({hasText:'AGV_POINTS_23_DRAFT_602030fe'}).count()===1)
  if(errors.length||blocked.length)console.log(JSON.stringify({errors,blocked}))
  check('No browser runtime errors or mutating requests',errors.length===0&&blocked.length===0)
  await writeFile(path.join(out,'result.json'),JSON.stringify({result:'PASS',checks,errors,blocked,physicalCommandsSent:0,programWrites:0},null,2))
}finally{await browser.close()}
