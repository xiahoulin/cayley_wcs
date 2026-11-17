"""Isolated browser checks for app-scoped dialogs; no real WCS/device mutations."""
import copy
import json
import os
import re
from pathlib import Path
from urllib.parse import urlparse
from playwright.sync_api import sync_playwright,expect

BASE=os.environ.get('WCS_CONTEXT_UI_URL','http://127.0.0.1:5205')
assert BASE in {'http://127.0.0.1:5205','http://127.0.0.1:5186'}
OUT=Path(__file__).resolve().parents[1]/'docs/deployments/application-context-20261116'
OUT.mkdir(parents=True,exist_ok=True)
PREFIX='deployed-' if BASE.endswith(':5186') else ''
APPS=[{'id':23,'app_code':'AGV_A','app_name':'车辆 A','direction':'downstream','device_type':'agv','adapter_type':'seer_agv','enabled':True,'protocol_id':101,'protocol_revision_id':101,'conn_params':{'ip':'127.0.0.1'}},
      {'id':24,'app_code':'SENSOR_A','app_name':'车辆 A · 振动传感器','direction':'downstream','device_type':'vibration_sensor','adapter_type':'dr164_sensor','enabled':True,'protocol_id':102,'protocol_revision_id':102,'conn_params':{}},
      {'id':27,'app_code':'AGV_B','app_name':'车辆 B','direction':'downstream','device_type':'agv','adapter_type':'seer_agv','enabled':True,'protocol_id':103,'protocol_revision_id':103,'conn_params':{'ip':'127.0.0.1'}},
      {'id':4,'app_code':'WMS','app_name':'WMS 上位应用','direction':'upstream','device_type':'none','adapter_type':'standard','enabled':True,'protocol_id':104,'protocol_revision_id':104,'conn_params':{}}]
PROTOCOLS=[{'id':101,'app_id':23,'protocol_code':'NAV_A','protocol_name':'A 导航','protocol_type':'tcp','version':'1','row_version':1,'lifecycle_state':'published','status':'enabled','function_api':3051,'published_revision_id':101},
           {'id':102,'app_id':24,'protocol_code':'SENSOR_A_POINTS','protocol_name':'振动点位','protocol_type':'modbus_tcp','version':'1','row_version':1,'lifecycle_state':'published','status':'enabled','published_revision_id':102},
           {'id':103,'app_id':27,'protocol_code':'NAV_B','protocol_name':'B 导航','protocol_type':'tcp','version':'1','row_version':1,'lifecycle_state':'published','status':'enabled','function_api':3051,'published_revision_id':103}]
MONITORED=[{'appId':a['id'],'appCode':a['app_code'],'appName':a['app_name'],'deviceType':a['device_type'],'adapterType':a['adapter_type'],'protocolType':'tcp','revisionId':a['protocol_revision_id'],'configurationEpoch':1,'enabled':True,'workMode':'normal','desiredState':'closed','state':'CONNECTED','connected':True,'lastHeartbeatAt':None,'retryCount':0,**({'sensorKind':'vibration_sensor','agvAppId':23,'gatewayId':201} if a['id']==24 else {})} for a in APPS if a['direction']=='downstream']
VEHICLES=[{'appId':a['id'],'appCode':a['app_code'],'appName':a['app_name'],'endpointRef':'fixture','motionEnabled':True,'connectionState':'CONNECTED','quality':'GOOD','ageMs':0,'queries':{}} for a in APPS if a['device_type']=='agv']
def gateway(app):return {'id':201 if app==23 else 202,'agv_app_id':app,'endpoint_ref':'fixture-gateway','enabled':False,'infrared_offset':0,'infrared_min':0,'infrared_max':600,'power_on_at':None,'power_evidence':None,'config_version':1}
def points(protocol):return [{'id':1001,'protocol_id':protocol,'template_code':'agv','template_version':4,'operation':'dispatch','direction':'request','point_scope':'business','field_name':'nav_station','symbol_name':'导航站点','logical_type':'STRING','data_type':'STRING','address':'3051:/id','required':True,'nullable':False,'row_version':1,'sort':1,'constraints':{'encoding':'UTF-8','max_length':128},'description':'站点'}]
FAULTS=[{'id':1,'app_id':23,'code':52200,'level':'error','name':'机器人被阻挡','message':'阻挡','suggestion':'移开障碍物','source_ref':'fixture'}]
CHECKS=[];ERRORS=[];UNEXPECTED=[];WRITES=[];READS=[]
def check(name,condition=True):assert condition,name;CHECKS.append(name)
def api(route):
    path=urlparse(route.request.url).path.removeprefix('/api');body=route.request.post_data_json or {};READS.append({'path':path,'body':body})
    if path=='/application/all':data=APPS
    elif path=='/application/adapter/options':data=[{'code':'seer_agv','name':'仙工 AGV'},{'code':'dr164_sensor','name':'传感器'},{'code':'standard','name':'通用适配器'}]
    elif path=='/application/reset-secret':WRITES.append({'path':path,'body':body});data={**next(a for a in APPS if a['id']==body['id']),'app_secret':'fixture-secret'}
    elif path=='/protocol/all':data=PROTOCOLS
    elif path=='/protocol/templates':data=[]
    elif path=='/protocol/detail':data=next(p for p in PROTOCOLS if p['id']==body['id'])
    elif path=='/protocol/point/list':data=points(body['id'])
    elif path=='/protocol/type/options':data=['STRING','FLOAT64','BOOL','INT32']
    elif path in {'/protocol/create','/protocol/update'}:
        WRITES.append({'path':path,'body':copy.deepcopy(body)});data={**body,'id':body.get('id',501),'lifecycle_state':'draft','row_version':1}
    elif path=='/dict/item/list-by-type':data=[{'item_value':v,'item_name':v} for v in (['tcp','modbus_tcp','http'] if body.get('typeCode')=='protocol_type' else ['agv','vibration_sensor','none'])]
    elif path=='/connection/applications':data=MONITORED
    elif path=='/connection/status':data={'connections':[],'slots':{'max':10,'used':0}}
    elif path=='/connection/state':data={**next(a for a in MONITORED if a['appId']==body['id']),'points':[],'serverTime':0,'staleAfterMs':6000,'settingReason':''}
    elif path=='/agv/list':data=VEHICLES
    elif path=='/agv/navigation/state':data={'appId':body['appId'],'revisionId':101,'configurationEpoch':1,'navigationEnabled':True,'canOperate':True,'lastCommand':None}
    elif path=='/telemetry/gateway/list':data=[gateway(body['agvAppId'])]
    elif path=='/telemetry/latest':data={'applicationManaged':True,'activeUnits':[],'gatewayId':body['gatewayId'],'endpointConfigured':False,'connectionState':'CONNECTED','configVersion':1,'measurements':{},'storage':{'queued':0,'dropped':0,'persistence':'AVAILABLE'},'serverTime':0}
    elif path=='/telemetry/gateway/configure':WRITES.append({'path':path,'body':copy.deepcopy(body)});data=gateway(body['agvAppId'])
    elif path=='/telemetry/gateway/applications':data={}
    elif path=='/telemetry/history':data={'rows':[],'totals':0}
    elif path=='/fault-code/application/list':data=[f for f in FAULTS if f['app_id']==body.get('appId',body.get('id'))]
    elif path in {'/fault-code/create','/fault-code/update'}:WRITES.append({'path':path,'body':copy.deepcopy(body)});data={**body,'id':body.get('id',2)}
    elif path=='/program/list':data=[]
    elif path=='/program/protocols':data=[{'app_id':a['id'],'app_name':a['app_name'],'protocol_id':a['protocol_id'],'protocol_name':'导航','revision_id':a['protocol_revision_id'],'revision_ids':[a['protocol_revision_id']],'function_api':3051,'available':True,'reason':'','inputs':[],'outputs':[],'operations':['execute']} for a in APPS if a['device_type']=='agv']
    elif path=='/webhook/list':data=[]
    elif path=='/binding/all':data=[]
    elif path=='/binding/check':data={'compatible':True,'fingerprint':'fixture','differences':[]}
    else:UNEXPECTED.append(path);route.abort();return
    route.fulfill(status=200,content_type='application/json',body=json.dumps({'isSuccess':True,'code':200,'data':data},ensure_ascii=False))
def screenshot(page,name):page.screenshot(path=str(OUT/(PREFIX+name+'.png')),full_page=True)
def close(page):page.locator('.modal-mask').last.get_by_role('button',name='取消',exact=True).or_(page.locator('.modal-mask').last.get_by_role('button',name='关闭',exact=True)).last.click()
def go(page,path):page.goto(BASE+'/#'+path)
try:
    with sync_playwright() as p:
        browser=p.chromium.launch(headless=True,executable_path=os.environ.get('WCS_HEADLESS_EXECUTABLE',r'C:/Users/57428/AppData/Local/ms-playwright/chromium_headless_shell-1228/chrome-headless-shell-win64/chrome-headless-shell.exe'))
        try:
            context=browser.new_context(viewport={'width':1500,'height':1100});context.route(BASE+'/api/**',api)
            context.add_init_script("localStorage.setItem('cayleywcs_token','isolated-fixture');localStorage.setItem('cayleywcs_user','admin');")
            page=context.new_page();page.on('pageerror',lambda e:ERRORS.append(str(e)));go(page,'/connection')
            for code,name in [('AGV_A','车辆 A'),('SENSOR_A','车辆 A · 振动传感器')]:
                row=page.locator('tbody tr').filter(has_text=code);expect(row).to_be_visible();row.get_by_role('button',name='采集配置与历史',exact=True).click()
                modal=page.get_by_role('dialog',name='采集配置与历史',exact=True)
                expect(modal.locator('h3 .application-context')).to_have_text(name)
                expect(modal.locator('.agv-page .application-context')).to_have_text('车辆 A')
                check('Scoped collection has no vehicle selector: '+code,modal.get_by_role('combobox',name='所属车辆').count()==0)
                if code=='SENSOR_A':
                    modal.get_by_role('button',name='编辑采集档案',exact=True).click();modal.get_by_role('button',name='保存档案',exact=True).click()
                    expect(modal.get_by_role('button',name='编辑采集档案',exact=True)).to_be_enabled()
                    check('Sensor gateway save keeps the captured parent vehicle',next(w for w in reversed(WRITES) if w['path']=='/telemetry/gateway/configure')['body']['agvAppId']==23)
                    screenshot(page,'sensor-collection')
                modal.get_by_role('button',name='关闭',exact=True).click()
            row=page.locator('tbody tr').filter(has_text='SENSOR_A');row.get_by_role('button',name='状态设置',exact=True).click();modal=page.get_by_role('dialog',name='状态设置',exact=True)
            expect(modal.locator('.application-context')).to_have_text('车辆 A · 振动传感器');check('State settings still keep the clicked application',modal.get_by_role('combobox').count()==0);modal.get_by_role('button',name='关闭',exact=True).click()
            page.locator('tbody tr').filter(has_text='AGV_A').get_by_role('button',name='导航至站点',exact=True).click();modal=page.get_by_role('dialog',name='导航至站点',exact=True)
            expect(modal.locator('.application-context')).to_have_text('车辆 A');check('Navigation keeps a static application name',modal.get_by_role('combobox').count()==0);modal.get_by_role('button',name='关闭',exact=True).click()
            page.get_by_role('button',name='接入 AGV / 传感器',exact=True).click();modal=page.get_by_role('dialog',name='采集配置与历史',exact=True)
            selector=modal.get_by_role('combobox',name='所属车辆');expect(selector).to_be_visible();selector.select_option('27')
            expect(modal.get_by_role('button',name='编辑采集档案',exact=True)).to_be_enabled();check('General collection entry still selects its target vehicle',selector.input_value()=='27')
            modal.get_by_role('button',name='编辑采集档案',exact=True).click();modal.get_by_role('button',name='保存档案',exact=True).click();expect(modal.get_by_role('button',name='编辑采集档案',exact=True)).to_be_enabled()
            check('General entry saves the explicitly selected vehicle',next(w for w in reversed(WRITES) if w['path']=='/telemetry/gateway/configure')['body']['agvAppId']==27);modal.get_by_role('button',name='关闭',exact=True).click()
            go(page,'/application');row=page.locator('tbody tr').filter(has_text='AGV_A');expect(row).to_be_visible();row.get_by_role('button',name='编辑',exact=True).click()
            modal=page.locator('.application-editor');expect(modal.locator('h3 .application-context')).to_have_text('车辆 A');check('Application editor labels its captured application');close(page)
            row.get_by_role('button',name='重置密钥',exact=True).click();page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click()
            modal=page.get_by_role('dialog',name='新应用密钥',exact=True);expect(modal.locator('.application-context')).to_have_text('车辆 A')
            check('Secret result keeps the original application name',next(w for w in reversed(WRITES) if w['path']=='/application/reset-secret')['body']['id']==23);close(page)
            row.get_by_role('button',name='协议',exact=True).click();expect(page.locator('#protocol-app-filter')).to_have_value('23')
            page.get_by_role('button',name='新建协议',exact=True).click();modal=page.get_by_role('dialog',name='新建协议',exact=True)
            expect(modal.locator('.application-context')).to_have_text('车辆 A');check('New protocol from an application needs no owner selection',modal.get_by_role('combobox',name='所属应用',exact=True).count()==0)
            modal.get_by_label('协议编码',exact=True).fill('SCOPED_NEW');modal.get_by_label('协议名称',exact=True).fill('固定所属应用')
            page.locator('#protocol-app-filter').evaluate("e=>{e.value='27';e.dispatchEvent(new Event('change',{bubbles:true}))}")
            expect(modal.locator('.application-context')).to_have_text('车辆 A');modal.get_by_role('button',name='保存',exact=True).click();expect(modal).not_to_be_visible()
            check('Protocol save cannot drift with a background filter change',next(w for w in reversed(WRITES) if w['path']=='/protocol/create')['body']['app_id']==23)
            page.locator('#protocol-app-filter').select_option('0');page.get_by_role('button',name='新建协议',exact=True).click();modal=page.get_by_role('dialog',name='新建协议',exact=True)
            expect(modal.get_by_role('combobox',name='所属应用',exact=True)).to_be_visible();check('General new protocol entry still chooses its owner');close(page)
            row=page.locator('tbody tr').filter(has_text='NAV_A');row.get_by_role('button',name='编辑',exact=True).click();modal=page.get_by_role('dialog',name='编辑协议',exact=True)
            expect(modal.locator('.application-context')).to_have_text('车辆 A');check('Existing protocol owner is text even from the general list',modal.get_by_role('combobox',name='所属应用',exact=True).count()==0);screenshot(page,'protocol-owner');close(page)
            row.get_by_role('button',name='复制协议',exact=True).click();modal=page.get_by_role('dialog',name='复制协议',exact=True)
            expect(modal.get_by_role('combobox',name='目标应用',exact=True)).to_be_visible();check('Copy protocol preserves destination application selection');close(page)
            row.get_by_role('button',name='点位配置',exact=True).click();modal=page.locator('.point-modal');modal.get_by_role('button',name='编辑',exact=True).first.click()
            editor=page.locator('.point-editor');expect(editor.locator('.application-context')).to_have_text('车辆 A');check('Nested point editor labels the fixed application');screenshot(page,'point-context');editor.get_by_role('button',name='取消',exact=True).click();modal.get_by_role('button',name='关闭',exact=True).click()
            go(page,'/fault-code');expect(page.locator('tbody tr').first).to_be_visible();page.locator('tbody tr').first.get_by_role('button',name='编辑',exact=True).click();modal=page.get_by_role('dialog',name=re.compile('^编辑故障码'))
            expect(modal.locator('.application-context')).to_have_text('车辆 A');check('Fault edit labels its captured application');screenshot(page,'fault-context');close(page)
            page.get_by_role('button',name='新建故障码',exact=True).click();modal=page.get_by_role('dialog',name=re.compile('^新建故障码'))
            expect(modal.locator('.application-context')).to_have_text('车辆 A');modal.get_by_label('名称',exact=True).fill('新增故障');modal.get_by_role('button',name='保存',exact=True).click();expect(modal).not_to_be_visible()
            check('New fault code keeps the selected application',next(w for w in reversed(WRITES) if w['path']=='/fault-code/create')['body']['app_id']==23)
            go(page,'/task');expect(page.get_by_role('combobox',name='应用',exact=True)).to_be_visible();check('Program authoring still chooses an application for a new node')
            go(page,'/webhook');page.get_by_role('button',name='新建订阅',exact=True).click();modal=page.get_by_role('dialog',name='新建 Webhook',exact=True)
            expect(modal.get_by_label('作用域应用（多选，留空=全部设备）',exact=True)).to_be_visible();check('Webhook keeps its business scope selection');close(page)
            go(page,'/binding-detail');page.get_by_role('button',name='新建绑定',exact=True).click();modal=page.get_by_role('dialog',name='新建绑定',exact=True)
            expect(modal.get_by_role('combobox',name='上位侧应用',exact=True)).to_be_visible();expect(modal.get_by_role('combobox',name='下位侧应用',exact=True)).to_be_visible();check('New bindings keep both endpoint selectors');close(page)
            check('No unexpected API calls',not UNEXPECTED);check('No JavaScript page errors',not ERRORS)
        finally:browser.close()
finally:
    (OUT/(PREFIX+'checks.json')).write_text(json.dumps({'taskId':'TASK-20261116-874205EE','origin':BASE,'passed':len(CHECKS),'checks':CHECKS,'pageErrors':ERRORS,'unexpectedRequests':UNEXPECTED,'productionWrites':False,'desktopInputUsed':False,'backend':'isolated API fixtures','capturedWrites':WRITES},ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({'passed':len(CHECKS),'pageErrors':len(ERRORS),'unexpectedRequests':len(UNEXPECTED)}))
