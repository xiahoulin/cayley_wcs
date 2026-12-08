import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'
import {createServer} from 'vite'
import vue from '@vitejs/plugin-vue'

// Fresh browser context, loopback fixture, and no connection to a warehouse backend.
const {chromium}=createRequire(import.meta.url)(process.env.CAYLEY_PLAYWRIGHT_MODULE||'playwright')
const server=await createServer({root:fileURLToPath(new URL('../',import.meta.url)),configFile:false,logLevel:'error',
  server:{host:'127.0.0.1',port:0,hmr:false},plugins:[vue(),{name:'timeout-test-page',configureServer(s){
    s.middlewares.use((req,res,next)=>{if(req.url!=='/')return next()
      res.setHeader('Content-Type','text/html; charset=utf-8')
      res.end('<div id="app"></div><script type="module" src="/tests/task-protocol-fixture.js"></script>')})
  }}]})
let browser
try {
  await server.listen()
  const origin='http://127.0.0.1:'+server.httpServer.address().port
  browser=await chromium.launch({headless:true,channel:process.env.CAYLEY_BROWSER_CHANNEL})
  const page=await browser.newPage({locale:'zh-CN'})
  page.setDefaultTimeout(8000)
  const errors=[]
  page.on('pageerror',e=>errors.push(e.message))
  const app={id:8,app_code:'SIM',app_name:'模拟输送',direction:'execute',adapter_type:'sim',enabled:true,conn_params:{}}
  const proto={id:94,app_id:8,protocol_code:'SIM1',protocol_name:'模拟输送协议',protocol_type:'sim',
    target_system:'测试',status:'enabled',lifecycle_state:'published',timeout_ms:60000,row_version:1}
  let localFileFailure=true
  let program={id:'fixture',name:'测试工程',definition:{nodes:[{id:'t',type:'TASK',children:[{id:'p',type:'PROTOCOL',
    label:'读取模拟输送',appId:8,protocolId:94,operation:'read',inputs:{},outputs:{}}]}]}}
  await page.route('**/*',async route=>{
    const u=new URL(route.request().url())
    if(u.origin!==origin)return route.abort()
    if(!u.pathname.startsWith('/api/'))return route.continue()
    const name=u.pathname.slice(4)
    let data=[]
    if(name==='/application/all')data=[app]
    else if(name==='/protocol/all')data=[proto]
    else if(name==='/protocol/update'){Object.assign(proto,route.request().postDataJSON());data=proto}
    else if(name==='/program/list')data=[program]
    else if(name==='/program/protocols')data=[{app_id:8,app_name:app.app_name,protocol_id:94,protocol_name:proto.protocol_name,
      timeout_ms:proto.timeout_ms,available:true,operations:['read'],inputs:[],outputs:[]}]
    else if(name==='/program/current')data={}
    else if(name==='/program/save'){program=route.request().postDataJSON();data=program}
    else if(name==='/program/project')data={files:{'program.js':'// fixture','steps.xml':localFileFailure?'<fixture/>':'<WcsProject main="fixture"/>'}}
    return route.fulfill({json:{isSuccess:true,code:0,data}})
  })
  const visit=path=>page.evaluate(path=>window.fixtureRoute(path),path)
  await page.goto(origin)
  await page.waitForFunction(()=>typeof window.fixtureRoute==='function')
  await visit('/protocol')
  await page.getByRole('row').filter({hasText:'模拟输送协议'}).getByRole('button',{name:'编辑',exact:true}).click()
  const field=page.getByLabel('协议超时（毫秒）',{exact:true})
  assert.equal(await field.inputValue(),'60000')
  await field.fill('900')
  await Promise.all([page.waitForResponse(r=>r.url().endsWith('/protocol/update')),page.getByRole('button',{name:'保存',exact:true}).click()])
  assert.equal(proto.timeout_ms,900)
  await visit('/task?programId=fixture')
  await page.getByRole('button',{name:/^读取模拟输送/}).click()
  const open=()=>page.getByRole('button',{name:/超时设置与返回值映射/}).click()
  const source=page.getByLabel('协议超时来源'),custom=page.getByLabel('本步协议超时（毫秒）')
  const close=()=>page.getByRole('dialog').getByRole('button',{name:'完成'}).click()
  const save=()=>Promise.all([page.waitForResponse(r=>r.url().endsWith('/program/project')),page.getByRole('button',{name:/^保存( \*)?$/}).click()])
  await open()
  assert.equal(await source.inputValue(),'inherit')
  await page.getByText(/协议默认值 900 毫秒/).waitFor()
  await source.selectOption('custom')
  assert.equal(await custom.inputValue(),'900')
  await custom.fill('1500');await close();await save()
  await page.getByText(/后台运行副本已保存，但本机工程保存失败/).waitFor()
  assert.equal(program.definition.nodes[0].children[0].timeoutMs,1500)
  assert.equal(proto.timeout_ms,900)
  localFileFailure=false
  await open();await source.selectOption('inherit');await close();await save()
  await page.getByText(/工程已保存到本机/).waitFor()
  assert.ok(!Object.hasOwn(program.definition.nodes[0].children[0],'timeoutMs'))
  assert.deepEqual(errors,[])
  console.log('PASS protocol default, step inheritance, isolated override, return to inheritance')
} finally {await browser?.close();await server.close()}
