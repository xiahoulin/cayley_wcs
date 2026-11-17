"""Run the deployed UI in an owned, headless browser; never attach to a desktop browser."""
import argparse
import hashlib
import json
import os
import re
import subprocess
import time
import zipfile
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'docs/deployments/industrial-ui-20261115/background'
URL = 'http://127.0.0.1:5202'
TASK = 'TASK-20261115-38A51339'
PAGES = [('/dashboard','实时看板'),('/task','任务编排'),('/parameters','参数设置'),
         ('/alarm','报警中心'),('/stats','运行统计'),('/application','应用管理'),
         ('/protocol','协议管理'),('/fault-code','故障码'),('/connection','连接监控'),
         ('/binding-grant','授权绑定'),('/binding-detail','绑定明细'),
         ('/webhook','Webhook'),('/dict','数据字典')]
CHECKS, FAILURES, ERRORS, REQUEST_FAILURES = [], [], [], []


def check(name, condition=True, detail=None):
    assert condition, name + (': ' + str(detail) if detail else '')
    CHECKS.append(name)
    print('PASS ' + name, flush=True)


def screenshot(page, name):
    page.evaluate('() => document.fonts.ready.then(() => true)')
    page.screenshot(path=str(OUT / (name + '.png')), full_page=False)


def login(page, base=URL):
    page.goto(base, wait_until='domcontentloaded')
    expect(page.get_by_label('用户名', exact=True)).to_be_visible()
    page.get_by_label('用户名', exact=True).fill(os.environ['WCS_TEST_USERNAME'])
    page.get_by_label('密码', exact=True).fill(os.environ['WCS_TEST_PASSWORD'])
    page.get_by_role('button', name='登 录', exact=True).click()
    expect(page.locator('.shell')).to_be_visible()


def nav(page, label):
    page.locator('aside').get_by_role('link', name=label, exact=True).click()
    expect(page.locator('.page-heading h1')).to_have_text(label)


def api(page, endpoint, data=None, base=URL):
    token = page.evaluate("localStorage.getItem('cayleywcs_token')")
    response = page.request.post(base + '/api' + endpoint, data=data or {},
                                 headers={'Authorization': 'Bearer ' + token})
    payload = response.json()
    assert payload['isSuccess'], endpoint + ': ' + str(payload.get('errorMessage'))
    return payload['data']


def posted(page, endpoint, action):
    with page.expect_response(lambda r: r.url.endswith('/api' + endpoint) and r.request.method == 'POST') as pending:
        action()
    payload = pending.value.json()
    assert payload['isSuccess'], endpoint + ': ' + str(payload.get('errorMessage'))
    return payload['data']


def modal(page):
    return page.locator('[aria-modal="true"]:visible').last


def close_modal(page):
    dialogs=page.locator('[aria-modal="true"]:visible')
    count=dialogs.count()
    dialog = modal(page)
    dialog.get_by_role('button', name=re.compile('^(取消|关闭|完成)$')).last.click()
    expect(dialogs).to_have_count(count-1)


def suite(page, name, action):
    try:
        action()
    except Exception as error:
        FAILURES.append({'suite': name, 'error': str(error)[:1600]})
        screenshot(page, 'failure-' + name)
        print('FAIL ' + name + ': ' + str(error)[:600], flush=True)
        page.goto(URL + '/#/dashboard', wait_until='domcontentloaded')
        page.reload(wait_until='domcontentloaded')
        expect(page.locator('.shell')).to_be_visible()


def visual(page):
    for path, label in PAGES:
        nav(page, label)
        page.wait_for_function("() => Array.from(document.images).filter(i => i.offsetParent !== null).every(i => i.complete && i.naturalWidth > 0)")
        check('Page renders with loaded icons: ' + label)
        check('No page-level horizontal overflow: ' + label,
              page.locator('.content').evaluate('(e) => e.scrollWidth <= e.clientWidth + 2'))
        screenshot(page, 'page-' + path[1:])
    tokens = page.evaluate("() => {const s=getComputedStyle(document.documentElement);return [s.getPropertyValue('--primary').trim(),s.getPropertyValue('--accent').trim(),s.getPropertyValue('--bg').trim()]}")
    check('Brand colors match Figma', tokens == ['#2f9af4','#f5a623','#f3f6fa'], tokens)
    check('All thirteen menu tabs stay open', page.get_by_role('tab').count() == 13)
    page.get_by_role('button', name='关闭Webhook', exact=True).click()
    check('Closing an inactive tab preserves the active page', page.locator('.page-heading h1').inner_text() == '数据字典')
    nav(page, 'Webhook')
    for width, height in [(1280,800),(1024,768),(768,1024),(390,844)]:
        page.set_viewport_size({'width':width,'height':height})
        for label in ['任务编排','参数设置','应用管理','数据字典']:
            nav(page,label)
            check(f'Responsive content fits at {width}: {label}', page.locator('.content').evaluate('(e) => e.scrollWidth <= e.clientWidth + 2'))
            screenshot(page, f'responsive-{width}-' + dict((v,k[1:]) for k,v in PAGES)[label])
    page.set_viewport_size({'width':1440,'height':960})


def parameters(page, fixture):
    for previous in api(page,'/program/parameters',{'scopeId':'system'}):
        if previous['name']=='ui_bg_value':api(page,'/program/parameter/delete',{'scopeId':'system','name':'ui_bg_value','version':previous['version']})
    nav(page,'参数设置')
    page.locator('.filter-bar select').select_option('system')
    page.get_by_role('button',name='新建参数',exact=True).click()
    d=modal(page)
    d.get_by_label('参数名',exact=True).fill('ui_bg_value')
    d.get_by_label('值',exact=True).fill('17')
    posted(page,'/program/parameter/save',lambda:d.get_by_role('button',name='保存',exact=True).click())
    row=page.get_by_role('row').filter(has_text='system.ui_bg_value')
    expect(row).to_contain_text('17')
    check('Parameter create persists a numeric value')
    row.get_by_role('button',name='编辑',exact=True).click()
    d=modal(page)
    d.get_by_label('值',exact=True).fill('not-json')
    d.get_by_role('button',name='保存',exact=True).click()
    expect(d.get_by_role('alert')).to_be_visible()
    check('Invalid parameter remains in its modal with an error')
    d.get_by_label('值',exact=True).fill('19')
    posted(page,'/program/parameter/save',lambda:d.get_by_role('button',name='保存',exact=True).click())
    expect(row).to_contain_text('19')
    check('Parameter edit persists its new value')
    page.locator('.filter-bar input').fill('ui_bg_value')
    nav(page,'应用管理')
    page.get_by_role('tab',name='参数设置',exact=True).click()
    expect(page.locator('.filter-bar input')).to_have_value('ui_bg_value')
    check('Tab caching retains an edited filter')
    page.locator('.filter-bar input').fill('')
    page.locator('.filter-bar select').select_option(fixture['visualProgramId'])
    expect(page.get_by_role('row').filter(has_text='task.station')).to_contain_text('AP0')
    check('Program parameter scope shows its own defaults')
    page.locator('.filter-bar select').select_option('system')
    expect(page.get_by_role('row').filter(has_text='system.ui_bg_value')).to_be_visible()
    screenshot(page,'parameters-saved')


def task_editor(page, fixture):
    nav(page,'任务编排')
    page.get_by_label('打开程序',exact=True).select_option(fixture['visualProgramId'])
    row=page.locator('.tree-row').filter(has_text=re.compile('循环送料|后台回归循环'))
    row.locator('button.node').click()
    page.get_by_label('节点名称',exact=True).fill('后台回归循环')
    expect(page.locator('.tree-row.selected')).to_contain_text('后台回归循环')
    page.get_by_role('button',name='关闭任务编排',exact=True).click()
    expect(page.get_by_role('alertdialog')).to_be_visible()
    page.get_by_role('alertdialog').get_by_role('button',name='取消',exact=True).click()
    expect(page.get_by_label('节点名称',exact=True)).to_have_value('后台回归循环')
    check('Unsaved tab close can be cancelled without losing edits')
    page.get_by_role('button',name='一直重复',exact=True).click()
    expect(page.get_by_label('重复次数',exact=True)).to_have_count(0)
    page.get_by_role('button',name='重复几次',exact=True).click()
    page.get_by_label('重复次数',exact=True).fill('3')
    program=posted(page,'/program/save',lambda:page.get_by_role('button',name='保存 *',exact=True).click())
    check('REPEAT modes and node names persist',program['definition']['nodes'][1]['repeatCount']==3 and program['definition']['nodes'][1]['label']=='后台回归循环')
    page.get_by_label('节点类型',exact=True).select_option('SCRIPT')
    page.get_by_label('节点名称',exact=True).fill('待删除测试脚本')
    page.get_by_label('JS 语句块',exact=True).fill('task.ui = 42;')
    page.get_by_role('button',name='添加节点',exact=True).click()
    expect(page.locator('.tree-row.selected')).to_contain_text('待删除测试脚本')
    before=page.locator('.tree-row .node-label').all_text_contents()
    page.get_by_role('button',name='上移',exact=True).click()
    moved=page.locator('.tree-row .node-label').all_text_contents()
    check('Move-up changes the tree order',moved.index('待删除测试脚本')<before.index('待删除测试脚本'))
    page.get_by_role('button',name='下移',exact=True).click()
    check('Move-down restores the tree order',page.locator('.tree-row .node-label').all_text_contents()==before)
    page.get_by_role('button',name='删除',exact=True).click()
    page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click()
    expect(page.locator('.tree-row').filter(has_text='待删除测试脚本')).to_have_count(0)
    check('Add and delete operate on the selected node')
    posted(page,'/program/save',lambda:page.get_by_role('button',name='保存 *',exact=True).click())
    page.get_by_role('button',name='JS 脚本',exact=True).click()
    expect(page.get_by_label('生成的 JS 代码',exact=True)).to_have_value(re.compile('后台回归循环'))
    screenshot(page,'generated-js')
    close_modal(page)
    with page.expect_download() as pending:
        page.get_by_role('button',name='导出',exact=True).click()
    archive=OUT/'ui-export.zip'
    pending.value.save_as(str(archive))
    with zipfile.ZipFile(archive) as zipped:
        names=zipped.namelist()
        check('Browser export downloads JS and XML',any(n.endswith('program.js') for n in names) and any(n.endswith('steps.xml') for n in names))
    page.get_by_role('button',name='导入',exact=True).click()
    with page.expect_file_chooser() as choosing:
        modal(page).get_by_role('button',name='选择 ZIP / JS 与 XML 文件',exact=True).click()
    choosing.value.set_files(str(archive))
    expect(page.get_by_role('status')).to_contain_text('工程导入完成')
    check('Browser import restores a fresh project',page.get_by_label('打开程序',exact=True).input_value()!=fixture['visualProgramId'])
    expect(page.locator('.tree-row').filter(has_text='后台回归循环')).to_be_visible()
    screenshot(page,'task-imported')


def task_runtime(page,fixture):
    nav(page,'任务编排')
    picker=page.get_by_label('打开程序',exact=True)
    picker.select_option(fixture['pauseProgramId'])
    started=posted(page,'/program/start',lambda:page.get_by_role('button',name='运行程序',exact=True).click())
    expect(page.locator('.tree-row.current')).to_have_count(1)
    check('Running step is highlighted on the program tree')
    page.get_by_role('button',name='暂停',exact=True).click()
    expect(page.locator('.run-row strong')).to_have_text('已暂停')
    expect(page.locator('.tree-row.paused')).to_have_count(1)
    check('Pause uses the tree and real paused state')
    snapshot=api(page,'/program/detail',{'runId':started['id']})
    screenshot(page,'task-paused')
    nav(page,'参数设置')
    page.get_by_role('tab',name='任务编排',exact=True).click()
    expect(page.locator('.run-row strong')).to_have_text('已暂停')
    check('Switching tabs preserves the paused run',api(page,'/program/detail',{'runId':started['id']})['parameters']==snapshot['parameters'])
    page.get_by_role('button',name='恢复',exact=True).click()
    expect(page.locator('.run-row strong')).to_have_text('运行中')
    check('Resume returns the original run to running')
    page.get_by_role('button',name='停止',exact=True).click()
    expect(page.locator('.run-row strong')).to_have_text('已停止')
    check('Stop reaches a terminal state in the editor')
    picker.select_option(fixture['visualProgramId'])
    posted(page,'/program/start',lambda:page.get_by_role('button',name='运行程序',exact=True).click())
    expect(page.locator('.run-row strong')).to_have_text('已完成')
    expect(page.get_by_role('status')).to_have_text('程序已完成')
    check('Completed program displays its completion notice')
    expect(page.locator('.tree-row').filter(has_text='后台回归循环')).to_contain_text('3 / 3')
    screenshot(page,'task-completed')
    failed=next(p for p in api(page,'/program/list') if p['name']=='界面回归_错误码')
    picker.select_option(failed['id'])
    posted(page,'/program/start',lambda:page.get_by_role('button',name='运行程序',exact=True).click())
    expect(page.locator('.run-row strong')).to_have_text('失败')
    expect(page.locator('.run-message')).to_contain_text('engine: WAIT_TIMEOUT')
    expect(page.locator('.tree-row.failed')).to_have_count(1)
    check('Failure highlights its step and preserves the source/code')
    screenshot(page,'task-failed')


def dialogs(page):
    cases=[('应用管理','新建应用','新建应用'),('协议管理','新建协议','新建协议'),
           ('故障码','新建故障码','新建故障码'),('绑定明细','新建绑定','新建绑定'),
           ('Webhook','新建订阅','新建 Webhook'),('数据字典','+ 类型','新建字典类型')]
    for index,(label,button,title) in enumerate(cases):
        nav(page,label)
        target=page.get_by_role('button',name=button,exact=True)
        expect(target).to_be_enabled()
        target.click()
        d=modal(page)
        expect(d).to_be_visible()
        check('Maintenance opens as an overlay: '+label, d.locator('h3').inner_text()==title)
        box=d.bounding_box();viewport=page.viewport_size
        check('Modal bounds fit the desktop: '+label, box['x']>=0 and box['y']>=0 and box['x']+box['width']<=viewport['width']+1 and box['y']+box['height']<=viewport['height']+1)
        screenshot(page,'dialog-'+str(index))
        d.press('Escape')
        expect(d).not_to_be_visible()
        check('Escape closes the modal without routing away: '+label,page.locator('.page-heading h1').inner_text()==label)
    nav(page,'协议管理')
    page.get_by_role('button',name='点位与版本',exact=True).first.click()
    d=modal(page)
    expect(d).to_be_visible()
    point=d.get_by_role('button',name=re.compile('^(查看|编辑)$')).first
    expect(point).to_be_visible()
    point.click()
    nested=modal(page)
    expect(nested.locator('h3')).to_have_text(re.compile('^(查看|编辑)点位$'))
    nested.press('Escape')
    expect(page.locator('.point-modal')).to_be_visible()
    check('Nested point details close back to their parent modal')
    close_modal(page)
    nav(page,'连接监控')
    page.get_by_role('button',name='状态设置',exact=True).first.click()
    expect(page.get_by_role('dialog',name='状态设置',exact=True)).to_be_visible()
    screenshot(page,'connection-state')
    close_modal(page)
    nav(page,'授权绑定')
    page.get_by_role('button',name='匹配详情',exact=True).first.click()
    expect(modal(page)).to_be_visible()
    screenshot(page,'binding-match')
    close_modal(page)
    check('Live state and compatibility details retain their overlay flow')


def app_protocol_crud(page):
    for old in api(page,'/application/all'):
        if old['app_code']=='UI_BG_APP':
            for protocol in api(page,'/protocol/all'):
                if protocol.get('app_id')==old['id']:api(page,'/protocol/delete',{'id':protocol['id']})
            api(page,'/application/delete',{'id':old['id']})
    nav(page,'应用管理')
    page.get_by_role('button',name='新建应用',exact=True).click();d=modal(page)
    d.get_by_label('应用编码',exact=True).fill('UI_BG_APP')
    d.get_by_label('应用名称',exact=True).fill('后台回归应用')
    d.get_by_label('方向',exact=True).select_option('upstream')
    d.get_by_label('设备类型',exact=True).select_option('none')
    d.get_by_label('启用',exact=True).select_option('false')
    created=posted(page,'/application/create',lambda:d.get_by_role('button',name='注册并配置协议',exact=True).click())
    expect(page.locator('.page-heading h1')).to_have_text('协议管理')
    check('Creating an application opens its protocol maintenance')
    page.get_by_role('button',name='刷新',exact=True).click()
    page.locator('.filter-bar select').first.select_option(str(created['id']))
    page.get_by_role('button',name='新建协议',exact=True).click();d=modal(page)
    d.get_by_label('所属应用（AppID）',exact=True).select_option(str(created['id']))
    d.get_by_label('协议编码',exact=True).fill('UI_BG_PROTOCOL')
    d.get_by_label('协议名称',exact=True).fill('后台回归协议')
    d.get_by_label('对接系统',exact=True).fill('UI_BG')
    d.get_by_label('协议类型',exact=True).select_option('http')
    posted(page,'/protocol/create',lambda:d.get_by_role('button',name='保存草稿',exact=True).click())
    row=page.get_by_role('row').filter(has_text='UI_BG_PROTOCOL');expect(row).to_be_visible()
    check('Protocol draft creates under its selected application')
    row.get_by_role('button',name='编辑',exact=True).click();d=modal(page)
    d.get_by_label('协议名称',exact=True).fill('后台回归协议已修改')
    posted(page,'/protocol/update',lambda:d.get_by_role('button',name='保存草稿',exact=True).click())
    expect(row).to_contain_text('后台回归协议已修改');check('Protocol draft edit persists')
    row.get_by_role('button',name='删除',exact=True).click()
    posted(page,'/protocol/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(row).to_have_count(0);check('Owned test protocol deletes through confirmation')
    nav(page,'应用管理');page.get_by_role('button',name='刷新',exact=True).click()
    row=page.get_by_role('row').filter(has_text='UI_BG_APP');expect(row).to_be_visible()
    row.get_by_role('button',name='编辑',exact=True).click();d=modal(page)
    d.get_by_label('应用名称',exact=True).fill('后台回归应用已修改')
    posted(page,'/application/update',lambda:d.get_by_role('button',name='保存',exact=True).click())
    expect(row).to_contain_text('后台回归应用已修改');check('Application edit persists')
    row.get_by_role('button',name='删除',exact=True).click()
    posted(page,'/application/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(row).to_have_count(0);check('Owned test application deletes without touching existing devices')


def fault_crud(page):
    nav(page,'故障码');page.get_by_role('button',name='新建故障码',exact=True).click();d=modal(page)
    d.get_by_label('故障码（数值）',exact=True).fill('88991')
    d.get_by_role('button',name='保存',exact=True).click()
    expect(d.locator('.tag.err')).to_be_visible()
    check('Fault validation is visible inside its modal')
    d.get_by_label('名称',exact=True).fill('后台回归故障')
    d.get_by_label('报警信息',exact=True).fill('只在隔离库验证')
    d.get_by_label('级别',exact=True).select_option('warn')
    d.get_by_label('处理建议',exact=True).fill('回归结束清理')
    d.get_by_label('资料来源/适用版本',exact=True).fill('UI regression fixture')
    posted(page,'/fault-code/create',lambda:d.get_by_role('button',name='保存',exact=True).click())
    page.locator('.filter-bar input').fill('88991')
    row=page.get_by_role('row').filter(has_text='88991');expect(row).to_contain_text('后台回归故障')
    check('Application fault configuration creates')
    row.get_by_role('button',name='编辑',exact=True).click();d=modal(page)
    d.get_by_label('名称',exact=True).fill('后台回归故障已修改')
    posted(page,'/fault-code/update',lambda:d.get_by_role('button',name='保存',exact=True).click())
    expect(row).to_contain_text('后台回归故障已修改');check('Application fault configuration updates')
    row.get_by_role('button',name='删除',exact=True).click()
    posted(page,'/fault-code/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(row).to_have_count(0);check('Owned test fault configuration deletes')


def dict_crud(page):
    for old in api(page,'/dict/type/list'):
        if old['type_code']=='' and old['type_name']=='':api(page,'/dict/type/delete',{'id':old['id']})
    nav(page,'数据字典');page.get_by_role('button',name='+ 类型',exact=True).click();d=modal(page)
    d.get_by_role('button',name='保存',exact=True).click()
    expect(d.locator('.tag.err')).to_be_visible()
    check('Dictionary validation is visible inside its modal')
    d.get_by_label('类型编码',exact=True).fill('ui_bg_type')
    d.get_by_label('类型名称',exact=True).fill('后台回归类型')
    posted(page,'/dict/type/create',lambda:d.get_by_role('button',name='保存',exact=True).click())
    page.get_by_role('button',name=re.compile('后台回归类型.*ui_bg_type')).click()
    page.get_by_role('button',name='+ 字典项',exact=True).click();d=modal(page)
    d.get_by_label('字典项编码',exact=True).fill('ui_bg_item')
    d.get_by_label('字典项名称',exact=True).fill('后台回归字典项')
    d.get_by_label('值',exact=True).fill('42')
    posted(page,'/dict/item/create',lambda:d.get_by_role('button',name='保存',exact=True).click())
    row=page.get_by_role('row').filter(has_text='ui_bg_item');expect(row).to_contain_text('42')
    check('Dictionary type and item create in the two-pane view')
    row.get_by_role('button',name='编辑',exact=True).click();d=modal(page)
    d.get_by_label('值',exact=True).fill('43')
    posted(page,'/dict/item/update',lambda:d.get_by_role('button',name='保存',exact=True).click())
    expect(row).to_contain_text('43');check('Dictionary item edit persists')
    row.get_by_role('button',name='删除',exact=True).click()
    posted(page,'/dict/item/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(row).to_have_count(0)
    page.locator('.dict-type').filter(has_text='ui_bg_type').get_by_role('button',name='删除',exact=True).click()
    posted(page,'/dict/type/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(page.locator('.dict-type').filter(has_text='ui_bg_type')).to_have_count(0)
    check('Owned dictionary item and type delete through confirmation')


def webhook_crud(page):
    nav(page,'Webhook');page.get_by_role('button',name='新建订阅',exact=True).click();d=modal(page)
    d.get_by_role('button',name='保存',exact=True).click()
    expect(d.get_by_role('alert')).to_be_visible();check('Webhook validation is visible in the modal')
    d.get_by_label('名称',exact=True).fill('后台回归回调')
    d.get_by_label('回调 URL（http/https）',exact=True).fill('http://127.0.0.1:9/ui-regression')
    d.get_by_label('签名密钥 secret',exact=True).fill('test-only-disabled')
    d.get_by_label('alarm.raised',exact=True).check()
    d.get_by_label('启用',exact=True).select_option('false')
    posted(page,'/webhook/create',lambda:d.get_by_role('button',name='保存',exact=True).click())
    row=page.get_by_role('row').filter(has_text='后台回归回调');expect(row).to_be_visible()
    check('Disabled test subscription creates without delivering an event')
    row.get_by_role('button',name='编辑',exact=True).click();d=modal(page)
    d.get_by_label('备注',exact=True).fill('updated by UI')
    posted(page,'/webhook/update',lambda:d.get_by_role('button',name='保存',exact=True).click())
    row.get_by_role('button',name='投递记录',exact=True).click()
    expect(modal(page)).to_be_visible();screenshot(page,'webhook-deliveries');close_modal(page)
    check('Subscription edit and delivery-history overlay work')
    row.get_by_role('button',name='删除',exact=True).click()
    posted(page,'/webhook/delete',lambda:page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click())
    expect(row).to_have_count(0);check('Owned test subscription deletes')


def production(context):
    page=context.new_page();page.set_default_timeout(10000)
    blocked=[];seen=set()
    allowed={'/login','/application/all','/application/adapter/options','/protocol/all','/protocol/templates','/protocol/point/list','/protocol/revisions','/protocol/type/options','/fault-code/application/list','/binding/all','/binding/check','/binding/granted','/monitor/ws-ticket','/connection/applications','/connection/status','/connection/state','/dashboard/devices','/agv/navigation/state','/alarm/active','/alarm/list','/dict/type/list','/dict/item/list-by-type','/program/list','/program/protocols','/program/runs','/program/parameters','/program/current','/program/detail','/stats/task-summary','/stats/device-utilization','/stats/alarm-top','/webhook/list','/webhook/deliveries'}
    def guard(route):
        endpoint=urlparse(route.request.url).path.removeprefix('/api');seen.add(endpoint)
        if endpoint in allowed:route.continue_()
        else:blocked.append(endpoint);route.abort('blockedbyclient')
    page.route('**/api/**',guard)
    page.on('pageerror',lambda error:ERRORS.append('production: '+str(error)))
    login(page,'http://127.0.0.1:5186')
    before={e:api(page,e,base='http://127.0.0.1:5186') for e in ['/application/all','/protocol/all','/program/list']}
    for path,label in PAGES:
        nav(page,label)
        page.wait_for_function("() => Array.from(document.images).filter(i => i.offsetParent !== null).every(i => i.complete && i.naturalWidth > 0)")
        check('Deployed production page renders: '+label)
        screenshot(page,'production-'+path[1:])
    nav(page,'任务编排')
    catalog=api(page,'/program/protocols',base='http://127.0.0.1:5186')
    native=next(p for p in catalog if p.get('function_api')==3051)
    page.get_by_label('应用',exact=True).select_option(str(native['app_id']))
    page.get_by_label('独立协议',exact=True).select_option(str(native['app_id'])+':'+str(native['revision_id']))
    page.get_by_label('目标站点',exact=True).fill('AP0')
    check('Deployed navigation node accepts a plain station',page.get_by_label('目标站点',exact=True).input_value()=='AP0')
    check('SEER navigation/status/localization/speed remain independent',sorted(p['function_api'] for p in catalog if p['app_id']==native['app_id'])==[1004,1005,1020,3051])
    page.get_by_role('button',name='超时设置与返回值映射 ›',exact=True).click()
    expect(modal(page)).to_contain_text('节点完成信息（WCS 判定）')
    screenshot(page,'production-navigation-mapping');close_modal(page)
    nav(page,'连接监控')
    page.get_by_role('row').filter(has_text='SEER_AGV_01').get_by_role('button',name='导航至站点',exact=True).click()
    expect(page.get_by_role('dialog',name=re.compile('导航至站点'))).to_be_visible()
    screenshot(page,'production-manual-navigation');close_modal(page)
    check('Manual navigation overlay opens without sending a command')
    nav(page,'报警中心');history=posted(page,'/alarm/list',lambda:page.get_by_role('button',name='历史记录',exact=True).click())
    expect(page.locator('tbody tr').first).not_to_contain_text('无报警')
    footer=page.locator('.table-footer');expect(footer).to_contain_text('1 /')
    if history['totals']>20:
        expect(footer.get_by_role('button',name='下一页',exact=True)).to_be_enabled()
        posted(page,'/alarm/list',lambda:footer.get_by_role('button',name='下一页',exact=True).click());expect(footer).to_contain_text('2 /')
        check('Deployed alarm history pages through the backend')
    after={e:api(page,e,base='http://127.0.0.1:5186') for e in before}
    check('Production application/protocol/program configuration stays unchanged',before==after)
    check('Production issued no mutating UI requests',not blocked,blocked)
    digest=hashlib.sha256(json.dumps(after,sort_keys=True).encode()).hexdigest()
    (OUT/'production-readonly.json').write_text(json.dumps({'taskId':TASK,'blockedRequests':blocked,'endpoints':sorted(seen),'configurationDigest':digest,'productionConfigurationUnchanged':before==after},ensure_ascii=False,indent=2),encoding='utf-8')
    page.close()


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--phase',choices=['all','visual','workflows','maintenance','production'],default='all')
    phase=parser.parse_args().phase
    state=json.loads(subprocess.check_output(['docker','inspect','wcs-ui-regression-backend'],text=True))[0]
    assert state['Config']['Labels']['com.cayleywcs.task']==TASK
    fixture=json.loads((ROOT/'docs/deployments/2026-11-15-industrial-ui-api-regression.json').read_text(encoding='utf-8'))
    OUT.mkdir(parents=True,exist_ok=True)
    default_executable=Path(os.environ['LOCALAPPDATA'])/'ms-playwright/chromium_headless_shell-1228/chrome-headless-shell-win64/chrome-headless-shell.exe'
    executable=Path(os.environ.get('WCS_HEADLESS_EXECUTABLE',str(default_executable)))
    assert executable.is_file(), 'Set WCS_HEADLESS_EXECUTABLE to an installed headless Chromium executable'
    with sync_playwright() as pw:
        browser=pw.chromium.launch(headless=True,executable_path=str(executable))
        context=browser.new_context(viewport={'width':1440,'height':960},device_scale_factor=1,accept_downloads=True)
        page=context.new_page();page.set_default_timeout(10000)
        page.on('pageerror',lambda error:ERRORS.append(str(error)))
        page.on('requestfailed',lambda req:REQUEST_FAILURES.append({'url':req.url.split('?')[0],'failure':req.failure}))
        try:
            page.goto(URL,wait_until='domcontentloaded')
            screenshot(page,'login')
            login(page)
            check('Fresh headless browser logs in through the UI')
            if phase in ['all','visual']:suite(page,'visual',lambda:visual(page));suite(page,'dialogs',lambda:dialogs(page))
            if phase in ['all','workflows']:
                suite(page,'parameters',lambda:parameters(page,fixture))
                suite(page,'task-editor',lambda:task_editor(page,fixture))
                suite(page,'task-runtime',lambda:task_runtime(page,fixture))
            if phase in ['all','maintenance']:
                suite(page,'app-protocol-crud',lambda:app_protocol_crud(page))
                suite(page,'fault-crud',lambda:fault_crud(page))
                suite(page,'dict-crud',lambda:dict_crud(page))
                suite(page,'webhook-crud',lambda:webhook_crud(page))
            if phase in ['all','production']:suite(page,'production-readonly',lambda:production(context))
            check('No uncaught browser errors',not ERRORS,ERRORS)
        finally:
            context.close();browser.close()
    receipt={'taskId':TASK,'phase':phase,'browser':'Chromium headless shell','headless':True,'freshContext':True,'browserClosed':True,
             'desktopInputUsed':False,'productionWrites':False,'checks':CHECKS,'failures':FAILURES,'pageErrors':ERRORS,
             'requestFailures':REQUEST_FAILURES,'passed':len(CHECKS),'failed':len(FAILURES),'viewport':{'width':1440,'height':960}}
    (OUT/('result-'+phase+'.json')).write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({'passed':len(CHECKS),'failed':len(FAILURES),'pageErrors':len(ERRORS),'receipt':str(OUT/('result-'+phase+'.json'))}),flush=True)
    raise SystemExit(1 if FAILURES or ERRORS else 0)


if __name__=='__main__':main()
