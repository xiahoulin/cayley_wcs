import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {mkdir,writeFile} from 'node:fs/promises'
import path from 'node:path'
const require=createRequire(import.meta.url)
const {chromium}=require(process.env.CAYLEY_BROWSER_MODULE_DIR?path.join(process.env.CAYLEY_BROWSER_MODULE_DIR,'playwright'):'playwright')
const url=process.env.CAYLEY_UI_URL||'http://127.0.0.1:5195'
const out=process.env.CAYLEY_UI_OUTPUT||path.resolve('../.logs/program-ui')
await mkdir(out,{recursive:true})
const browser=await chromium.launch({channel:process.env.CAYLEY_BROWSER_CHANNEL||'msedge',headless:true})
const page=await browser.newPage({viewport:{width:1440,height:1100}})
const errors=[]
page.on('pageerror',e=>errors.push(e.message))
const checks=[]
const check=(name,condition)=>{assert(condition,name);checks.push(name);console.log('PASS',name)}
async function postSaved(pathname,action){const [response]=await Promise.all([page.waitForResponse(r=>r.url().endsWith(pathname)&&r.request().method()==='POST'),action()]);const body=await response.json();assert(body.isSuccess,body.errorMessage);return body.data}
try{
  await page.goto(url)
  await page.locator('input[autocomplete="username"]').fill(process.env.WCS_TEST_USERNAME||'admin')
  await page.locator('input[type="password"]').fill(process.env.WCS_TEST_PASSWORD||'1')
  await page.getByRole('button',{name:'登 录',exact:true}).click()
  await page.getByRole('link',{name:'任务编排',exact:true}).click()
  await page.getByLabel('程序名称').fill('浏览器编排验收 '+Date.now())
  const nodeType=page.locator('.grid > section').first().locator('select').first()
  await nodeType.selectOption('SET');await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.getByLabel('目标',{exact:true}).fill('task.answer')
  await page.getByLabel('值',{exact:true}).fill('=6 * 7')
  await nodeType.selectOption('WAIT');await page.getByRole('button',{name:'添加节点',exact:true}).click()
  await page.getByLabel('等待毫秒',{exact:true}).fill('8000')
  const program=await postSaved('/program/save',()=>page.getByRole('button',{name:'保存 *',exact:true}).click())
  check('switching nodes preserves expression edits',program.definition.nodes[0].value.expr==='6 * 7')
  check('editor saves ordered node tree',program.definition.nodes.map(n=>n.type).join(',')==='SET,WAIT')
  await page.getByRole('button',{name:'开始任务',exact:true}).click()
  await page.waitForFunction(()=>[...document.querySelectorAll('.executing')].some(n=>n.textContent.includes('WAIT')))
  check('current running node is highlighted',await page.locator('.executing').count()===1)
  await page.getByRole('button',{name:'暂停',exact:true}).click()
  await page.locator('strong').filter({hasText:/^已暂停$/}).waitFor()
  await page.screenshot({path:path.join(out,'runtime-paused.png'),fullPage:true})
  await page.getByRole('button',{name:'恢复',exact:true}).click()
  await page.locator('[role="status"]').filter({hasText:'任务完成'}).waitFor({timeout:20000})
  check('completion notice displayed',true)
  const parameters=JSON.parse(await page.locator('section.panel').last().locator('pre').first().textContent())
  check('computed task output is 42',parameters.answer===42)
  await page.screenshot({path:path.join(out,'runtime-completed.png'),fullPage:true})
  await page.getByRole('link',{name:'参数设置',exact:true}).first().click()
  const key='ui_'+Date.now()
  await page.getByLabel('参数名',{exact:true}).fill(key)
  await page.getByLabel('值',{exact:true}).fill('17')
  await postSaved('/program/parameter/save',()=>page.getByRole('button',{name:'新增参数',exact:true}).click())
  const row=page.getByRole('row').filter({hasText:'system.'+key});await row.waitFor()
  check('system parameter visible after save',(await row.textContent()).includes('17'))
  await row.getByRole('button',{name:'编辑',exact:true}).click();await page.getByLabel('值',{exact:true}).fill('19')
  await postSaved('/program/parameter/save',()=>page.getByRole('button',{name:'保存修改',exact:true}).click())
  await page.waitForFunction(k=>[...document.querySelectorAll('tr')].some(r=>r.textContent.includes(k)&&r.textContent.includes('19')),key)
  check('parameter edit updates value and version',(await row.textContent()).includes('19'))
  await page.screenshot({path:path.join(out,'parameters.png'),fullPage:true})
  check('no browser runtime errors',errors.length===0)
  await writeFile(path.join(out,'result.json'),JSON.stringify({checks,errors,result:'PASS'},null,2))
}finally{await browser.close()}
