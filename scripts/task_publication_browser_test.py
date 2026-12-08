"""Run with Playwright against a disposable WCS. The labelled loopback test relay points only to the test backend."""
import os
import socket
import subprocess
import time
import uuid
from pathlib import Path
from urllib.request import urlopen

from playwright.sync_api import expect, sync_playwright


def main():
    relay = os.environ['WCS_PUBLICATION_TEST_RELAY']
    assert relay.startswith('wcs-pub-') and relay.endswith('-entry')
    label = subprocess.check_output(['docker', 'inspect', '--format',
        '{{index .Config.Labels "com.cayleywcs.task"}}', relay], text=True).strip()
    assert label == os.environ['WCS_PUBLICATION_TEST_LABEL'] and label.startswith('TASK-')
    addr = subprocess.check_output(['docker', 'port', relay, '20021/tcp'], text=True).strip()
    assert addr.startswith('127.0.0.1:') and addr.split(':')[1].isdigit()
    front = Path(__file__).resolve().parents[1] / 'frontend'
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    origin = f'http://127.0.0.1:{port}'
    server = subprocess.Popen(['node', 'node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', str(port),
        '--strictPort'], cwd=front, env=dict(os.environ, CAYLEYWCS_BACKEND='http://'+addr),
        creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0), stdout=subprocess.DEVNULL)
    try:
        for _ in range(100):
            if server.poll() is not None:
                raise RuntimeError('test Vite exited')
            try:
                with urlopen(origin, timeout=1):
                    break
            except OSError:
                time.sleep(.1)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(headless=True, **({'executable_path': os.environ['WCS_HEADLESS_EXECUTABLE']}
                if 'WCS_HEADLESS_EXECUTABLE' in os.environ else {}))
            page = browser.new_page(viewport={'width': 1366, 'height': 768})
            errors = []
            page.on('pageerror', lambda exc: errors.append(str(exc)))
            token = ''

            def api(path, data=None):
                res = page.request.post(origin+'/api'+path, data=data or {},
                    headers={'Authorization':'Bearer '+token} if token else {}).json()
                assert res['isSuccess'], (path, res.get('errorMessage'))
                return res['data']

            token = api('/login', dict(user_name=os.environ['WCS_TEST_USERNAME'],
                password=os.environ['WCS_TEST_PASSWORD']))['access_token']
            owner = next(a['id'] for a in api('/program/task/applications') if a['app_code']=='WMS-MAIN')
            key = uuid.uuid4().hex[:10]
            contract = api('/program/task/contract/save', dict(appId=owner, code='ARGS_'+key,
                name='周转参数', points=[], action='create'))
            root = dict(type='TASK', id='root', ownerAppId=owner, taskCode='TEST_'+key, taskName='周转任务 '+key,
                protocolMode='task', protocolCode=contract['code'],
                children=[dict(id='set', type='SET', target='task.amount', value=1)])
            name = '浏览器工程_'+key
            task_id = api('/program/save', dict(name=name, storage='local', definition=dict(nodes=[root])))['id']
            files = api('/program/project', dict(programId=task_id))['files']
            page.goto(origin)
            page.evaluate("token=>{localStorage.setItem('cayleywcs_token',token);localStorage.setItem('cayleywcs_user','admin')}",token)
            page.goto(origin+'/#/task-publication')
            page.reload()
            table = page.get_by_role('table',name='任务发布列表')
            expect(table.get_by_role('columnheader')).to_have_text(['任务名称','任务编码','调用应用','任务协议','操作'])
            row = table.get_by_role('row').filter(has_text=root['taskCode'])
            expect(row).to_contain_text('周转参数')
            expect(row).to_contain_text('WMS-MAIN')
            row.get_by_role('button', name='编辑',exact=True).click()
            expect(page.get_by_label('打开程序',exact=True)).to_have_value(task_id)
            expect(page.get_by_label('任务协议',exact=True).locator('option:checked')).to_have_text('周转参数')
            # Native file handles and IndexedDB in a new browser profile. Two saved locations, including an old name.
            page.evaluate("""async ([id,name,files])=>{
                const m=await import('/src/program/localProject.ts'), root=await navigator.storage.getDirectory();
                const a=await root.getDirectoryHandle('A',{create:true}), b=await root.getDirectoryHandle('B',{create:true});
                await m.writeLocalProject(a,'原名称',id,files); await m.writeLocalProject(b,name,id,files);
                await m.rememberDirectory(id,b);
                const d=await b.getDirectoryHandle(name); await d.getFileHandle('保留.txt',{create:true});
                const other=await a.getDirectoryHandle('另一工程',{create:true});await other.getFileHandle('steps.xml',{create:true});
            }""", [task_id,name,files])
            page.get_by_role('link', name='任务发布',exact=True).first.click()

            def act(label):
                row.get_by_role('button', name=label,exact=True).click()
                page.get_by_role('alertdialog').get_by_role('button', name='确认',exact=True).click()

            act('发布'); expect(row).to_contain_text('已发布 · v1')
            act('发布新版本'); expect(row).to_contain_text('已发布 · v2')
            act('下架'); expect(row).to_contain_text('已下架')
            assert api('/program/task/publication', dict(programId=task_id))==[]
            # Lose ownership evidence for one local copy. The server deletion still succeeds and cleanup remains retryable.
            page.evaluate("""async name=>{const b=await (await navigator.storage.getDirectory()).getDirectoryHandle('B');
                await (await b.getDirectoryHandle(name)).removeEntry('steps.xml')}""", name)
            act('删除'); expect(row).to_have_count(0)
            expect(page.get_by_role('button', name='重试清理')).to_be_visible()
            assert not any(p['id']==task_id for p in api('/program/list'))
            page.reload()
            expect(page.get_by_role('button', name='重试清理')).to_be_visible()
            page.evaluate("""async ([name,xml])=>{const b=await (await navigator.storage.getDirectory()).getDirectoryHandle('B');
                const f=await (await b.getDirectoryHandle(name)).getFileHandle('steps.xml',{create:true});
                const w=await f.createWritable();await w.write(xml);await w.close()}""",[name,files['steps.xml']])
            page.get_by_role('button', name='重试清理').click()
            expect(page.get_by_role('button', name='重试清理')).to_have_count(0)
            local = page.evaluate("""async name=>{const r=await navigator.storage.getDirectory(),
                a=await r.getDirectoryHandle('A'),b=await (await r.getDirectoryHandle('B')).getDirectoryHandle(name);
                const list=async d=>{const names=[];for await(const name of d.keys())names.push(name);return names.sort()};
                return [await list(a),await list(b)]}""",name)
            assert local==[['另一工程'],['保留.txt']],local
            # The HTTP reply may disappear after commit. Reload must offer cleanup only after verifying absence.
            second = dict(root, taskCode='REPLY_'+key, taskName='应答中断 '+key)
            other = api('/program/save', dict(name='应答工程_'+key, storage='local', definition=dict(nodes=[second])))['id']
            page.get_by_role('button',name='刷新',exact=True).click()
            other_row = table.get_by_role('row').filter(has_text=second['taskCode'])
            page.route('**/api/program/task/delete', lambda route: (route.fetch(), route.abort('failed')),times=1)
            other_row.get_by_role('button',name='删除',exact=True).click()
            page.get_by_role('alertdialog').get_by_role('button',name='确认',exact=True).click()
            expect(other_row).to_have_count(0)
            page.reload()
            expect(page.get_by_role('button',name='重试清理')).to_be_visible()
            assert not any(p['id']==other for p in api('/program/list'))
            page.get_by_role('button',name='重试清理').click()
            expect(page.get_by_role('button',name='重试清理')).to_have_count(0)
            assert not errors,errors
            print('PASS: browser + real API, edit, publish v1/v2, withdraw, delete, retry after reload/lost reply, both local copies and unrelated files')
            browser.close()
    finally:
        server.terminate()
        server.wait(timeout=15)


if __name__ == '__main__':
    main()
