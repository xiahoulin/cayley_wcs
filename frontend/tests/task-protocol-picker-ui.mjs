import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'

const require=createRequire(import.meta.url)
const {chromium}=require(process.env.CAYLEY_PLAYWRIGHT_MODULE||'playwright')
const root=fileURLToPath(new URL('../',import.meta.url))
const server=await createServer({
  root,configFile:false,logLevel:'error',server:{host:'127.0.0.1',port:25470,hmr:false},
  plugins:[vue(),{
    name:'protocol-picker-fixture',
    configureServer(s){s.middlewares.use((req,res,next)=>{
      if(req.url!=='/')return next()
      res.setHeader('Content-Type','text/html; charset=utf-8')
      res.end('<meta charset="utf-8"><div id="app"></div><script type="module" src="/tests/task-protocol-fixture.js"></script>')
    })}
  }]
})
let browser
try {
  await server.listen()
  const url='http://127.0.0.1:'+server.httpServer.address().port
  browser=await chromium.launch({headless:true,channel:process.env.CAYLEY_BROWSER_CHANNEL})
  const page=await browser.newPage({locale:'zh-CN'})
  const failures=[]
  page.on('response',r=>{if(r.status()>=400)console.error(r.status(),r.url())})
  page.on('pageerror',e=>{failures.push(e.message);console.error(e.message)})
  page.on('console',entry=>{if(entry.type()==='error')console.error(entry.text())})
  const apps=[{id:4,app_code:'WMS',app_name:'上位应用',direction:'upstream',protocol_id:91,adapter_type:'standard',enabled:true,conn_params:{}}]
  const protocols=[{id:91,app_id:4,protocol_code:'HTTP',protocol_name:'HTTP设备点位协议',protocol_type:'http',target_system:'WMS',status:'enabled',lifecycle_state:'published',row_version:1}]
  const field={id:100,protocol_id:91,field_name:'destination',symbol_name:'目的地',direction:'request',logical_type:'STRING',data_type:'STRING',template_code:'stacker',operation:'dispatch',point_scope:'business',address:'destination',required:true,nullable:false,constraints:{},row_version:1}
  const points=[field],contracts=[{code:'stacker',name:'自定义参数协议',points:[]}]
  let program={id:'fixture',name:'测试工程',definition:{nodes:[{id:'root',type:'TASK',ownerAppId:4,protocolCode:'stacker',protocolMode:'stacker',protocolId:91,taskCode:'TRANSFER',children:[]}]}}
  const calls=[]
  const endpoint='/program/task/contract/'
  await page.route(url+'/api/**',async route=>{
    const request=route.request(),body=request.postDataJSON(),path=new URL(request.url()).pathname.slice(4)
    calls.push({path,body})
    let data
    if(path===endpoint+'device-options'){
      assert.deepEqual(body,{appId:4})
      data=protocols.filter(p=>p.id===apps[0].protocol_id).map(p=>({protocolId:p.id,label:p.protocol_name}))
    }else if(path===endpoint+'stacker')data=points.filter(p=>p.protocol_id===body.protocolId)
    else if(path===endpoint+'list')data=contracts
    else if(path===endpoint+'save'){
      const {appId,action,...value}=body
      assert.equal(appId,4)
      const i=contracts.findIndex(p=>p.code===value.code)
      if(action==='update'){assert.ok(i>=0);contracts[i]=value}else{assert.equal(action,'create');assert.equal(i,-1);contracts.push(value)}
      data=value
    }else if(path==='/program/list')data=[program]
    else if(path==='/program/protocols')data=[]
    else if(path==='/program/task/applications'||path==='/application/all')data=apps
    else if(path==='/program/current')data={}
    else if(path==='/program/save'){program=body;data=program}
    else if(path==='/program/project')data={files:{'program.js':'// browser fixture','steps.xml':'<WcsProject main="fixture"/>'}}
    else if(path==='/protocol/all')data=protocols
    else if(path==='/protocol/templates'||path==='/dict/item/list-by-type'||path==='/application/adapter/options')data=[]
    else if(path==='/protocol/point/list')data=points.filter(p=>p.protocol_id===body.id)
    else if(path==='/protocol/type/options')data=['STRING','BOOL']
    else if(path==='/protocol/detail')data=protocols.find(p=>p.id===body.id)
    else if(path==='/protocol/clone'){
      assert.deepEqual(body,{id:91,app_id:4});data={...protocols[0],id:92,protocol_code:'HTTP_COPY',protocol_name:'HTTP设备点位协议（副本）'}
      protocols.push(data);points.push({...field,id:101,protocol_id:92})
    }else if(path==='/protocol/point/update'){
      const i=points.findIndex(p=>p.id===body.id);assert.ok(i>=0);points[i]={...body,row_version:body.row_version+1};data=points[i]
    }else if(path==='/protocol/update'){const p=protocols.find(p=>p.id===body.id);Object.assign(p,body);data=p}
    else if(path==='/application/update'){Object.assign(apps[0],body);data=apps[0]}
    else{failures.push(path);return route.fulfill({status:404,json:{errorMessage:path}})}
    return route.fulfill({json:{isSuccess:true,code:0,data}})
  })
  const visit=async path=>page.evaluate(path=>window.fixtureRoute(path),path)
  const picker=page.getByLabel('任务协议',{exact:true})
  const waitSelected=label=>page.waitForFunction(label=>Array.from(document.querySelectorAll('select')).some(s=>s.selectedOptions[0]?.textContent===label),label)
  await page.goto(url)
  await waitSelected('HTTP设备点位协议')
  assert.equal(await picker.inputValue(),'device/91')
  await page.getByRole('link',{name:'查看所属应用协议'}).click()
  const source=page.getByRole('row').filter({hasText:'HTTP设备点位协议'}).first()
  await source.getByRole('button',{name:'复制协议'}).click()
  await page.getByRole('button',{name:'复制到应用',exact:true}).click()
  await page.getByRole('heading',{name:'HTTP设备点位协议（副本） 点位配置'}).waitFor()
  await page.locator('.point-table').getByRole('button',{name:'编辑'}).click()
  await page.getByLabel('中文名称',{exact:true}).fill('副本目的地')
  await page.getByRole('button',{name:'保存点位'}).click()
  await page.locator('.point-table').getByText('副本目的地',{exact:true}).waitFor()
  assert.equal(points[0].symbol_name,'目的地');assert.equal(apps[0].protocol_id,91)
  assert.equal(calls.filter(x=>x.path==='/protocol/update').length,0)
  await page.getByRole('button',{name:'关闭',exact:true}).click()
  await source.getByRole('button',{name:'编辑',exact:true}).click()
  await page.getByLabel('协议名称',{exact:true}).fill('当前点位协议')
  await page.getByRole('button',{name:'保存',exact:true}).click()
  await visit('/task?programId=fixture')
  await waitSelected('当前点位协议')
  assert.equal(await picker.inputValue(),'device/91')
  await picker.selectOption('task/stacker')
  await page.getByRole('link',{name:'维护任务参数点位'}).click()
  const manager=page.getByRole('region',{name:'任务参数点位'})
  await manager.getByRole('button',{name:'复制',exact:true}).click()
  await manager.getByLabel('协议编码').fill('COPY')
  await manager.getByLabel('协议名称').fill('独立副本')
  await manager.getByRole('button',{name:'新增点位'}).click()
  await manager.getByLabel('字段编码').fill('amount')
  await manager.getByLabel('点位名称').fill('数量')
  await manager.getByRole('button',{name:'保存',exact:true}).click()
  const copied=manager.getByRole('row').filter({hasText:'COPY'})
  await copied.getByRole('button',{name:'编辑'}).click()
  await manager.getByLabel('协议名称').fill('当前数量协议')
  await manager.getByRole('button',{name:'保存',exact:true}).click()
  await copied.getByText('当前数量协议',{exact:true}).waitFor()
  assert.deepEqual(contracts[0],{code:'stacker',name:'自定义参数协议',points:[]})
  await manager.getByRole('link',{name:'返回任务编排'}).click()
  await picker.selectOption('task/COPY')
  await page.getByRole('button',{name:/^保存( \*)?$/}).click()
  await page.getByText(/工程已保存到本机/).waitFor()
  assert.equal(program.definition.nodes[0].protocolCode,'COPY');assert.ok(!('protocolId' in program.definition.nodes[0]))
  assert.equal(await page.evaluate(async()=>{const dir=await(await navigator.storage.getDirectory()).getDirectoryHandle('测试工程');return (await(await dir.getFileHandle('steps.xml')).getFile()).text()}),'<WcsProject main="fixture"/>')
  await picker.selectOption('device/91')
  await page.getByRole('button',{name:/^保存( \*)?$/}).click()
  await page.waitForResponse(r=>r.url().endsWith('/program/project'))
  assert.equal(program.definition.nodes[0].protocolId,91);assert.equal(program.definition.nodes[0].protocolMode,'stacker')
  await visit('/protocol?appId=4');program.definition.nodes[0].protocolId=7777;await visit('/task?programId=fixture')
  await waitSelected('所选协议不可用')
  assert.equal(await picker.inputValue(),'device/7777');assert.equal(await picker.locator('option:checked').evaluate(option=>option.disabled),true)
  await visit('/application')
  await page.getByRole('row').filter({hasText:'上位应用'}).getByRole('button',{name:'编辑',exact:true}).click()
  const activeProtocol=page.getByLabel('启用本应用协议')
  assert.equal(await activeProtocol.inputValue(),'91')
  await activeProtocol.selectOption('92')
  await page.getByRole('button',{name:'保存',exact:true}).click()
  await activeProtocol.waitFor({state:'hidden'})
  assert.equal(apps[0].protocol_id,92)
  await visit('/task?programId=fixture')
  await picker.selectOption('device/92')
  await page.getByLabel('destination',{exact:true}).waitFor()
  assert.match(await page.getByRole('row').filter({hasText:'destination'}).innerText(),/副本目的地/)
  assert.ok(!calls.some(x=>/protocolRevision|revisionId|published_revision_id|protocol_revision_id|"version":/.test(JSON.stringify(x))))
  assert.deepEqual(failures,[])
  console.log('PASS real Vue pages on loopback fixture: save current protocol name, clone and edit points independently, task parameter copy/update, task selection/save/OPFS reload, unavailable identity, no protocol revisions')
} finally {
  await browser?.close()
  await server.close()
}
