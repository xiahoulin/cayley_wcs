"""Headless UI fixtures only; no production API, device command or native desktop input."""
import copy
import json
import os
import time
from pathlib import Path
from urllib.parse import urlparse
from playwright.sync_api import sync_playwright, expect

BASE = 'http://127.0.0.1:5206'
OUT = Path(__file__).resolve().parents[1] / 'docs/deployments/unified-collection-20261116'
OUT.mkdir(parents=True, exist_ok=True)
APPS = [dict(id=23, app_code='SEER_AGV_01', app_name='仙工 AGV 01', direction='downstream',
             device_type='agv', adapter_type='seer_agv', enabled=True, protocol_id=102, protocol_revision_id=102, conn_params={})]
PROTOCOLS = [dict(id=id, app_id=23, protocol_name=name, protocol_code='SEER_23_'+str(api), protocol_type='tcp',
                  target_system='AGV', function_api=api, version='1', status='enabled', lifecycle_state='published', row_version=1, published_revision_id=id)
             for id, api, name in [(101, 3051, '导航至站点'), (102, 1020, '导航状态查询'), (103, 1005, '速度查询')]]

def point(id, proto, field, label, address, type='INT32', direction='response'):
    return dict(id=id, protocol_id=proto, template_code='agv', template_version=4, operation='result' if direction=='response' else 'dispatch',
                direction=direction, point_scope='business', field_name=field, symbol_name=label, logical_type=type, data_type=type,
                address=address, required=True, nullable=False, constraints={}, value_range='', scale=1, sort=id, row_version=1)

POINTS = {101: [point(1001,101,'nav_station','目标站点','3051:/id','STRING','request')],
          102: [point(2001,102,'nav_task_status','导航任务状态','1020:/task_status'), point(2002,102,'ret_code','返回码','1020:/ret_code')],
          103: [point(3001,103,'speed_vx','X 方向速度','1005:/vx','FLOAT64'), point(3002,103,'ret_code','返回码','1005:/ret_code')]}
CONFIG = dict(appId=23, appName='仙工 AGV 01', epoch=1,
              bindings=[dict(protocol_id=102, operation_key='read', acquisition_mode='POLL', interval_ms=1000, enabled=True, pointIds=[2001,2002])],
              displayPointIds=[2001])
WRITES, ERRORS, UNEXPECTED, CHECKS = [], [], [], []
CONFLICT = False

def configuration():
    cfg = copy.deepcopy(CONFIG)
    cfg['protocols'] = [dict(id=p['id'],name=p['protocol_name'],code=p['protocol_code'],type='tcp',collectable=p['id']!=101,
                             reason='导航下发属于设备动作，禁止加入周期采集' if p['id']==101 else '',modes=['POLL'],faults=False,points=copy.deepcopy(POINTS[p['id']])) for p in PROTOCOLS]
    return cfg

def state():
    now = int(time.time()*1000)
    selected = {id for b in CONFIG['bindings'] if b['enabled'] for id in b['pointIds']}
    return dict(appId=23,appCode='SEER_AGV_01',appName='仙工 AGV 01',deviceType='agv',adapterType='seer_agv',protocolId=102,protocolType='tcp',
                revisionId=102,configurationEpoch=1,enabled=True,workMode='normal',desiredState='open',state='RUNNING',connected=True,lastHeartbeatAt=now,retryCount=0,
                serverTime=now,staleAfterMs=6000,settingReason='',faults=dict(supported=True,quality='GOOD',receivedAt=now,active=[],unconfiguredCodes=[]),
                points=[dict(key='point:'+str(p['id']),pointId=p['id'],protocolId=proto,protocolName=next(v['protocol_name'] for v in PROTOCOLS if v['id']==proto),
                             collected=p['id'] in selected,field=p['field_name'],label=p['symbol_name'],type=p['logical_type'],scope='business',address=p['address'],description='',unit='',constraints={},
                             readable=p['direction']=='response',writable=False,canSet=False,reason='设备反馈，只读',value=4 if p['field_name']=='nav_task_status' else 0,
                             sampleValue=0,quality='GOOD' if p['id'] in selected else 'NOT_COLLECTED',receivedAt=now,staleAfterMs=6000) for proto,ps in POINTS.items() for p in ps])

def api(route):
    global CONFIG, CONFLICT
    path = urlparse(route.request.url).path.removeprefix('/api')
    body = route.request.post_data_json or {}
    code, error = 200, ''
    if path=='/application/all': data=APPS
    elif path=='/application/adapter/options': data=[dict(code='seer_agv',name='仙工 SRC')]
    elif path=='/protocol/all': data=PROTOCOLS
    elif path=='/protocol/templates': data=[]
    elif path=='/protocol/detail': data=next(p for p in PROTOCOLS if p['id']==body['id'])
    elif path=='/protocol/point/list': data=POINTS[body['id']]
    elif path=='/protocol/type/options': data=['BOOL','INT32','FLOAT64','STRING']
    elif path=='/dict/item/list-by-type': data=[dict(item_value=v,item_name=v) for v in ('agv','tcp')]
    elif path=='/connection/applications': data=[state()]
    elif path=='/connection/status': data=dict(connections=[],slots=dict(max=10,used=1))
    elif path=='/connection/state': data=state()
    elif path=='/collection/configuration': data=configuration()
    elif path=='/collection/save':
        WRITES.append(dict(path=path,body=copy.deepcopy(body)))
        if CONFLICT: code,error,data=409,'采集配置已被修改，请刷新后重试',None; CONFLICT=False
        else:
            assert body['appId']==23
            selected={id for b in body['bindings'] if b['enabled'] for id in b['pointIds']}
            assert set(body['displayPointIds']) <= selected
            CONFIG={**copy.deepcopy(body),'appName':'仙工 AGV 01','epoch':body['epoch']+1}; data=configuration()
    elif path in {'/protocol/point/create','/protocol/point/update'}:
        WRITES.append(dict(path=path,body=copy.deepcopy(body))); proto=body['protocol_id']
        data={**body,'id':body.get('id',9001),'row_version':body.get('row_version',0)+1}
        POINTS[proto]=[p for p in POINTS[proto] if p['id']!=data['id']]+[data]
    elif path=='/protocol/point/delete':
        WRITES.append(dict(path=path,body=body));POINTS[102]=[p for p in POINTS[102] if p['id']!=body['id']];data=True
    else: UNEXPECTED.append(path);route.abort();return
    route.fulfill(status=200,content_type='application/json',body=json.dumps(dict(isSuccess=code==200,code=code,errorMessage=error,data=data),ensure_ascii=False))

def check(name, condition=True):
    assert condition, name
    CHECKS.append(name)

with sync_playwright() as p:
    browser=p.chromium.launch(headless=True,executable_path=os.environ.get('WCS_HEADLESS_EXECUTABLE',r'C:/Users/57428/AppData/Local/ms-playwright/chromium_headless_shell-1228/chrome-headless-shell-win64/chrome-headless-shell.exe'))
    try:
        context=browser.new_context(viewport=dict(width=1500,height=1050)); context.route(BASE+'/api/**',api)
        context.add_init_script("localStorage.setItem('cayleywcs_token','collection-ui-fixture');localStorage.setItem('cayleywcs_user','admin');")
        page=context.new_page();page.on('pageerror',lambda e:ERRORS.append(str(e)))
        page.goto(BASE+'/#/application'); row=page.locator('tbody tr').filter(has_text='SEER_AGV_01');row.get_by_role('button',name='采集配置',exact=True).click()
        modal=page.get_by_role('dialog',name='应用采集配置',exact=True);expect(modal).to_be_visible();expect(modal.locator('h3 .application-context')).to_have_text('仙工 AGV 01')
        check('Application entry fixes the current application',modal.get_by_role('combobox',name='选择应用').count()==0)
        page.screenshot(path=str(OUT/'collection-desktop.png'),full_page=True)
        modal.get_by_role('combobox',name='采集协议').select_option('101');expect(modal.get_by_role('button',name='加入采集',exact=True)).to_be_disabled()
        check('Navigation command cannot be polled')
        modal.get_by_role('combobox',name='采集协议').select_option('103');modal.get_by_role('button',name='加入采集',exact=True).click()
        modal.get_by_role('checkbox',name='展示 ret_code',exact=True).check();modal.get_by_role('checkbox',name='采集 ret_code',exact=True).uncheck()
        expect(modal.get_by_role('checkbox',name='展示 ret_code',exact=True)).not_to_be_checked();expect(modal.get_by_role('checkbox',name='展示 ret_code',exact=True)).to_be_disabled()
        check('Removing collection also removes its dashboard display')
        modal.get_by_role('combobox',name='采集协议').select_option('102');modal.get_by_role('spinbutton',name='采集间隔（ms）',exact=True).fill('1500')
        modal.get_by_role('button',name='保存采集配置',exact=True).click();expect(modal.get_by_role('status')).to_contain_text('已保存')
        check('Multiple sources and interval survive save',len(CONFIG['bindings'])==2 and CONFIG['bindings'][0]['interval_ms']==1500)
        item=modal.locator('tbody tr').filter(has_text='nav_task_status');item.get_by_role('button',name='编辑',exact=True).click()
        editor=page.locator('.point-editor');expect(editor).to_be_visible();expect(editor.locator('.application-context')).to_have_text('仙工 AGV 01')
        editor.get_by_role('textbox',name='中文名称',exact=True).fill('导航任务状态（已编辑）');editor.get_by_role('button',name='保存点位',exact=True).click();expect(editor).not_to_be_visible()
        expect(modal.get_by_role('checkbox',name='采集 nav_task_status',exact=True)).to_be_checked();check('Shared point editor keeps the point identity and selection',POINTS[102][-1]['id']==2001)
        modal.get_by_role('button',name='新增协议点位',exact=True).click();editor=page.locator('.point-editor')
        editor.get_by_role('textbox',name='逻辑字段编码（区分大小写）',exact=True).fill('extra_diagnostic');editor.get_by_role('textbox',name='中文名称',exact=True).fill('补充诊断')
        editor.get_by_role('combobox',name='用途',exact=True).select_option('internal');editor.get_by_role('textbox',name='原生地址',exact=True).fill('1020:/extra');editor.get_by_role('button',name='保存点位',exact=True).click();expect(editor).not_to_be_visible()
        item=modal.locator('tbody tr').filter(has_text='extra_diagnostic');expect(item).to_be_visible();item.get_by_role('button',name='删除点位',exact=True).click()
        page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click();expect(item).not_to_be_visible();check('Create/update/delete reuse protocol point APIs')
        CONFLICT=True;modal.get_by_role('spinbutton',name='采集间隔（ms）',exact=True).fill('1700');modal.get_by_role('button',name='保存采集配置',exact=True).click()
        expect(modal.get_by_role('alert')).to_contain_text('已被修改');expect(modal.get_by_role('spinbutton',name='采集间隔（ms）',exact=True)).to_have_value('1700');check('Conflicting save retains pending edits')
        modal.get_by_role('button',name='保存采集配置',exact=True).click();expect(modal.get_by_role('status')).to_contain_text('已保存')
        for width in [1280,800]:
            page.set_viewport_size(dict(width=width,height=950));page.screenshot(path=str(OUT/f'collection-{width}.png'),full_page=True)
            box=modal.bounding_box();assert box and box['x']>=0 and box['x']+box['width']<=width+1;check(f'Modal fits {width}px viewport')
        modal.get_by_role('button',name='关闭',exact=True).click();page.set_viewport_size(dict(width=1500,height=1050))
        page.goto(BASE+'/#/connection');page.locator('tbody tr').filter(has_text='SEER_AGV_01').get_by_role('button',name='采集配置',exact=True).click();expect(modal).to_be_visible()
        expect(modal.locator('h3 .application-context')).to_have_text('仙工 AGV 01');expect(modal.get_by_role('combobox',name='采集协议')).to_be_visible()
        page.screenshot(path=str(OUT/'collection-connection.png'),full_page=True);check('Connection entry opens the same fixed-application editor');modal.get_by_role('button',name='关闭',exact=True).click()
        page.goto(BASE+'/#/protocol?appId=23');page.locator('.table-panel tbody tr').filter(has_text='导航状态查询').get_by_role('button',name='点位配置',exact=True).click()
        parent=page.locator('.point-modal');parent.locator('tbody tr').filter(has_text='nav_task_status').get_by_role('button',name='编辑',exact=True).click();expect(page.locator('.point-editor')).to_be_visible()
        page.locator('.point-editor').get_by_role('button',name='取消',exact=True).click();check('Protocol management shares the same point editor')
        check('No browser runtime errors',not ERRORS);check('Every API request stays inside fixtures',not UNEXPECTED)
    finally:
        browser.close()

receipt=dict(taskId='TASK-20261116-BE2BE247',checks=CHECKS,errors=ERRORS,unexpectedRequests=UNEXPECTED,writes=[v['path'] for v in WRITES],headless=True,productionApiUsed=False)
(OUT/'ui-checks.json').write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps(dict(passed=len(CHECKS),errors=ERRORS,unexpectedRequests=UNEXPECTED),ensure_ascii=False))
