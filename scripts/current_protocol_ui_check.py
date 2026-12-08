"""Read-only checks in headless Chromium; supply WCS_READONLY_TOKEN in the environment."""
import json
import os
from pathlib import Path
from urllib.request import Request, urlopen
from playwright.sync_api import sync_playwright, expect

BASE=os.environ.get('WCS_READONLY_UI_URL','http://127.0.0.1:5186')
OUT=Path(os.environ.get('WCS_READONLY_UI_OUTPUT',Path(__file__).resolve().parents[1]/'frontend/test-results/current-protocol'))
OUT.mkdir(parents=True,exist_ok=True)
TOKEN=os.environ['WCS_READONLY_TOKEN']
CHECKS=[]
ERRORS=[]
BLOCKED=[]
READS={'/application/all','/application/adapter/options','/protocol/all','/protocol/detail','/protocol/templates','/protocol/point/list','/protocol/type/options','/dict/item/list-by-type',
       '/program/list','/program/task/applications','/program/task/contract/list','/program/task/contract/device-options','/program/task/contract/stacker','/program/protocols','/program/current','/program/detail','/program/parameters','/monitor/ws-ticket','/connection/applications','/connection/status','/connection/state'}
def api(path):
    with urlopen(Request(BASE+'/api'+path,data=b'{}',headers={'Content-Type':'application/json','Authorization':'Bearer '+TOKEN}),timeout=15) as response:
        result=json.load(response)
    assert result['isSuccess'],result.get('errorMessage')
    return result['data']
def check(name,condition=True):
    assert condition,name
    CHECKS.append(name)
def capture(page,name):page.screenshot(path=str(OUT/(name+'.png')),full_page=True)
def guard(route):
    request=route.request
    path=request.url.split('/api',1)[-1].split('?',1)[0]
    if '/api/' in request.url and path not in READS:
        BLOCKED.append(path);route.abort();return
    route.continue_()
def flatten(nodes):
    for n in nodes:
        yield n
        yield from flatten(n.get('children',[]))
        yield from flatten(n.get('branches',[]))

protocols=api('/protocol/all')
apps=api('/application/all')
programs=api('/program/list')
catalog=api('/program/protocols')
with sync_playwright() as p:
    browser=p.chromium.launch(headless=True,executable_path=os.environ.get('WCS_HEADLESS_EXECUTABLE',r'C:/Users/57428/AppData/Local/ms-playwright/chromium_headless_shell-1228/chrome-headless-shell-win64/chrome-headless-shell.exe'))
    try:
        context=browser.new_context(viewport={'width':1440,'height':1050},device_scale_factor=1)
        context.add_init_script('localStorage.setItem("cayleywcs_token",'+json.dumps(TOKEN)+');localStorage.setItem("cayleywcs_user","admin");')
        context.route('**/*',guard)
        page=context.new_page();page.on('pageerror',lambda e:ERRORS.append(str(e)))
        page.goto(BASE+'/#/protocol');expect(page.locator('tbody tr').first).to_be_visible()
        check('No snapshot identifiers, history or activation controls',all(s not in page.locator('body').inner_text() for s in ['版本 #','已发布版本','选择启用版本','固定发布版本','复制草稿']))
        check('Protocol table has no version column',page.get_by_role('columnheader',name='版本',exact=True).count()==0)
        capture(page,'protocols')
        protocol=next(row for row in protocols if row.get('function_api')==1005 and not row.get('superseded'))
        row=page.locator('tbody tr').filter(has_text=protocol['protocol_code'])
        row.get_by_role('button',name='点位配置',exact=True).click()
        modal=page.locator('.point-modal');expect(modal).to_be_visible()
        check('Published points edit directly',modal.get_by_role('button',name='编辑',exact=True).first.is_enabled())
        check('Point panel has no revision/publish UI',all(s not in modal.inner_text() for s in ['已发布版本','版本 #','检查并发布','选择启用版本']))
        capture(page,'points')
        modal.get_by_role('button',name='编辑',exact=True).first.click()
        editor=page.locator('.point-editor');expect(editor).to_be_visible()
        check('Point fields are editable',editor.get_by_label('原生地址',exact=True).is_enabled())
        check('Internal template version is hidden',editor.get_by_label('模板版本',exact=True).count()==0)
        capture(page,'point-editor');editor.get_by_role('button',name='取消',exact=True).click();modal.get_by_role('button',name='关闭',exact=True).click()
        row.get_by_role('button',name='编辑',exact=True).click()
        expect(page.get_by_label('版本',exact=True)).to_have_count(0)
        check('Protocol editor has no version field')
        capture(page,'protocol-editor');page.get_by_role('button',name='取消',exact=True).click()
        page.goto(BASE+'/#/application');expect(page.locator('tbody tr').first).to_be_visible()
        check('Application list hides snapshot numbers','版本 #' not in page.locator('body').inner_text())
        app=next(a for a in apps if a.get('adapter_type')!='seer_agv')
        page.locator('tbody tr').filter(has_text=app['app_code']).get_by_role('button',name='编辑',exact=True).click()
        check('Application editor has no snapshot selector',page.get_by_label('固定发布版本',exact=True).count()==0)
        capture(page,'application-editor');page.get_by_role('button',name='取消',exact=True).click()
        page.goto(BASE+'/#/task');expect(page.get_by_label('打开程序',exact=True)).to_be_visible()
        program=next(row for row in programs if any(n.get('type')=='PROTOCOL' for n in flatten(row['definition']['nodes'])))
        page.get_by_label('打开程序',exact=True).select_option(program['id'])
        protocol_nodes=[n for n in flatten(program['definition']['nodes']) if n.get('type')=='PROTOCOL']
        target=protocol_nodes[0]
        for n in page.get_by_role('tree').get_by_role('treeitem').all():
            if (target.get('label') or '应用协议') in n.inner_text():n.click();break
        options=page.get_by_label('独立协议',exact=True).locator('option').all_text_contents()
        check('Task protocol choices hide snapshot IDs',all('发布 #' not in text for text in options))
        chosen=next(c for c in catalog if c['app_id']==target['appId'] and target['protocolId']==c['protocol_id'])
        expect(page.get_by_label('独立协议',exact=True)).to_have_value(str(chosen['app_id'])+':'+str(chosen['protocol_id']))
        check('Existing task selects its current protocol')
        capture(page,'task-protocol')
        check('No browser JavaScript errors',not ERRORS);check('No business write or history requests',not BLOCKED)
    finally:browser.close()
(OUT/'ui-check.json').write_text(json.dumps({'passed':len(CHECKS),'checks':CHECKS,'pageErrors':ERRORS,'blockedRequests':BLOCKED,'productionWrites':False,'desktopInputUsed':False},ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({'passed':len(CHECKS),'pageErrors':len(ERRORS),'blockedRequests':len(BLOCKED)}))
