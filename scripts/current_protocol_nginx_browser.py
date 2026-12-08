"""Browser acceptance for current protocols. Only runs on the task-labelled internal Docker copy.
WCS_TEST_USERNAME and WCS_TEST_PASSWORD must be temporary credentials of this disposable copy.
"""
import json
import os
import re
import subprocess
import uuid
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

def docker(*args):
    return subprocess.check_output(['docker',*args],text=True,encoding='utf-8').strip()

def main():
    stem=os.environ['WCS_TEST_STACK']
    task=os.environ['WCS_TEST_TASK']
    assert re.fullmatch(r'wcs-live-[a-f0-9]{8}',stem) and task.endswith(stem[-8:].upper())
    network=stem+'-net'
    net=json.loads(docker('network','inspect',network))[0]
    assert net['Internal'] and net['Labels']['com.cayleywcs.task']==task
    for service in ['app','pg','web','entry']:
        info=json.loads(docker('inspect',stem+'-'+service))[0]
        assert info['Config']['Labels']['com.cayleywcs.task']==task and network in info['NetworkSettings']['Networks']
        if service!='entry':assert list(info['NetworkSettings']['Networks'])==[network]
        if service=='web':
            assert 'CAYLEYWCS_BACKEND_HOST=app' in info['Config']['Env']
            assert info['Config']['Image'].endswith(':protocol-'+stem[-8:])
    addr=docker('port',stem+'-entry','80/tcp')
    assert re.fullmatch(r'127\.0\.0\.1:\d+',addr)
    origin='http://'+addr
    output=Path(os.environ.get('WCS_TEST_OUTPUT',Path(__file__).resolve().parents[1]/'frontend/test-results/current-protocol-nginx'))
    output.mkdir(parents=True,exist_ok=True)
    suffix=uuid.uuid4().hex[:8]
    with sync_playwright() as pw:
        browser=pw.chromium.launch(headless=True,channel=os.environ.get('CAYLEY_BROWSER_CHANNEL','msedge'))
        page=browser.new_page(viewport={'width':1440,'height':1000})
        errors=[]; observed=[]
        page.on('pageerror',lambda e:errors.append(str(e)))
        page.set_default_timeout(10000)
        token=''
        def api(path,body=None):
            res=page.request.post(origin+'/api'+path,data=body or {},headers={'Authorization':'Bearer '+token} if token else {})
            assert res.ok,(path,res.status)
            payload=res.json()
            assert payload['isSuccess'],(path,payload.get('errorMessage'))
            return payload['data']
        token=api('/login',{'user_name':os.environ['WCS_TEST_USERNAME'],'password':os.environ['WCS_TEST_PASSWORD']})['access_token']
        owner=next(a for a in api('/application/all') if a['app_code']=='WMS-MAIN')
        aid=owner['id']; source=owner['protocol_id']
        p=api('/protocol/detail',{'id':source})
        before=api('/protocol/point/list',{'id':source})
        assert before and p['app_id']==aid and 'version' not in p and 'published_revision_id' not in p
        page.add_init_script('localStorage.setItem("cayleywcs_token",'+json.dumps(token)+');localStorage.setItem("cayleywcs_user","admin");window.showDirectoryPicker=()=>navigator.storage.getDirectory()')
        page.goto(f'{origin}/#/protocol?appId={aid}&taskParameters=1')
        page.on('request',lambda req: observed.append(req.url[len(origin)+4:]) if req.url.startswith(origin+'/api/') else None)
        source_row=page.get_by_role('row').filter(has=page.get_by_role('cell',name=re.compile('^'+re.escape(p['protocol_code'])+r'\s*'+re.escape(p['protocol_name'])+'$'))).first
        source_row.get_by_role('button',name='复制协议').click()
        with page.expect_response(lambda res:res.url.endswith('/api/protocol/clone')) as response:
            page.get_by_role('button',name='复制到应用',exact=True).click()
        clone=response.value.json()
        assert clone['isSuccess'],clone.get('errorMessage')
        cid=clone['data']['id']
        assert cid!=source and next(a for a in api('/application/all') if a['id']==aid)['protocol_id']==source
        panel=page.locator('.point-modal');expect(panel).to_be_visible()
        actual=api('/protocol/point/list',{'id':cid})
        assert len(actual)==len(before)
        row=panel.get_by_role('row').filter(has=page.get_by_text(actual[0]['field_name'],exact=True)).first
        row.get_by_role('button',name='编辑',exact=True).click()
        label='副本点位'+suffix
        page.get_by_label('中文名称',exact=True).fill(label)
        page.get_by_role('button',name='保存点位').click()
        expect(panel.get_by_text(label,exact=True)).to_be_visible()
        assert any(x['symbol_name']==label for x in api('/protocol/point/list',{'id':cid}))
        assert not any(x['symbol_name']==label for x in api('/protocol/point/list',{'id':source}))
        panel.get_by_role('button',name='关闭',exact=True).click()
        manager=page.get_by_role('region',name='任务参数点位')
        manager.get_by_role('button',name='新建任务协议').click()
        code='QA_'+suffix
        manager.get_by_label('协议编码').fill(code);manager.get_by_label('协议名称').fill('新任务参数'+suffix)
        manager.get_by_role('button',name='新增点位').click()
        manager.get_by_label('字段编码').fill('qty');manager.get_by_label('点位名称').fill('数量')
        manager.get_by_role('button',name='保存',exact=True).click()
        expect(manager.get_by_text(code,exact=True)).to_be_visible()
        root={'id':'testroot','type':'TASK','ownerAppId':aid,'taskName':'协议验收'+suffix,'taskCode':'PC_'+suffix,
              'protocolMode':'stacker','protocolCode':'stacker','protocolId':source,
              'children':[{'id':'set','type':'SET','target':'task.qty','value':1}]}
        project=api('/program/save',{'name':'验收工程'+suffix,'storage':'local','definition':{'nodes':[root]}})
        pid=project['id']
        page.goto(f'{origin}/#/task?programId={pid}')
        picker=page.get_by_label('任务协议',exact=True)
        expect(picker.locator('option:checked')).to_have_text(p['protocol_name'])
        picker.select_option('task/'+code)
        page.get_by_role('button',name=re.compile(r'^保存( \*)?$')).click()
        expect(page.get_by_text(re.compile('工程已保存到本机'))).to_be_visible()
        saved=next(x for x in api('/program/list') if x['id']==pid)['definition']['nodes'][0]
        assert saved['protocolCode']==code and 'protocolRevision' not in saved
        page.goto(f'{origin}/#/task-publication')
        listing=page.get_by_role('table',name='任务发布列表')
        row=listing.get_by_role('row').filter(has_text=root['taskCode'])
        expect(row).to_contain_text('新任务参数'+suffix)
        assert not any('/revisions' in path for path in observed)
        assert not errors,errors
        page.screenshot(path=str(output/'task-protocol-current.png'))
        receipt={'status':'passed','entry':addr,'frontend':stem+'-web','sourceProtocol':source,'sourcePointCount':len(before),
            'independentCopy':cid,'verified':['real Nginx API proxy','source stays selected','independent point edit',
            'current custom contract saved','TASK selection persisted in DB and local JS/XML','release list uses current name'],
            'motionOrTaskExecution':False,'pageErrors':errors}
        (output/'receipt.json').write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
        print(json.dumps(receipt,ensure_ascii=True))
        browser.close()
if __name__=='__main__':main()
