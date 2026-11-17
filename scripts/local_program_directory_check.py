"""Headless native-picker contract checks with real browser file handles in temporary OPFS.

All WCS API calls use isolated fixtures. No production data or native desktop input is used.
Run against the Vite development server on 5204.
"""
import copy
import json
import os
import subprocess
from pathlib import Path
from urllib.parse import urlparse
from playwright.sync_api import sync_playwright, expect

BASE=os.environ.get('WCS_LOCAL_SAVE_UI_URL','http://127.0.0.1:5204')
assert BASE in {'http://127.0.0.1:5204','http://127.0.0.1:5186'}
REPORT_TAG=os.environ.get('WCS_LOCAL_SAVE_REPORT_TAG','local-program-directory-20261116')
assert REPORT_TAG and all(c.isalnum() or c in '-_' for c in REPORT_TAG)
OUT=Path(__file__).resolve().parents[1]/'docs/deployments'/REPORT_TAG
OUT.mkdir(parents=True,exist_ok=True)
PREFIX='deployed-' if BASE.endswith(':5186') else ''
HELPER=subprocess.check_output(['node','--input-type=module','-e',"import fs from 'node:fs';import ts from 'typescript';const js=ts.transpileModule(fs.readFileSync('src/program/localProject.ts','utf8'),{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.ESNext}}).outputText;process.stdout.write('data:text/javascript;base64,'+Buffer.from(js).toString('base64'));"],cwd=Path(__file__).resolve().parents[1]/'frontend',encoding='utf-8')
PROGRAM={'id':'local-directory-check','name':'本机程序','directory':'legacy/line1','project_path':'legacy/line1/本机程序',
         'projectPath':'~/wcsdata/agv-script/legacy/line1/本机程序','definition':{'nodes':[{'id':'step1','type':'SCRIPT','label':'记录参数','script':'task.count = 1;','children':[]}]}}
CHECKS=[];ERRORS=[];SAVES=[];UNEXPECTED=[]
def check(name,condition=True):
    assert condition,name
    CHECKS.append(name)
def project_files():
    steps='\n'.join('  await wcs.step('+json.dumps({k:v for k,v in n.items() if k not in {'children','branches'}},ensure_ascii=False,sort_keys=True)+', async () => {}, []);' for n in PROGRAM['definition']['nodes'])
    return {'program.js':"'use strict';\nmodule.exports = async function program(wcs) {\n"+steps+"\n};\n",
            'steps.xml':'<?xml version="1.0" encoding="UTF-8"?><WcsProject schema="1" main="'+PROGRAM['id']+'"><Program id="'+PROGRAM['id']+'"/></WcsProject>'}
def api(route):
    path=urlparse(route.request.url).path.removeprefix('/api')
    if path=='/program/list':data=[PROGRAM]
    elif path=='/program/protocols':data=[]
    elif path=='/program/current':data={}
    elif path=='/program/project':data={'program':PROGRAM,'files':project_files()}
    elif path=='/program/save':
        body=route.request.post_data_json
        assert body.get('storage')=='local','Local saves must use ID-based server runtime storage'
        assert body.get('directory')==(PROGRAM.get('directory','') if body.get('id') else ''),'Local directory must not replace the server runtime directory'
        assert 'localDirectory' not in body
        SAVES.append(copy.deepcopy(body));PROGRAM.update(body)
        if not PROGRAM['id']:PROGRAM['id']='local-directory-created'
        data=PROGRAM
    else:
        UNEXPECTED.append(path);route.abort();return
    route.fulfill(status=200,content_type='application/json',body=json.dumps({'isSuccess':True,'code':200,'data':data},ensure_ascii=False))
INIT='''localStorage.setItem('cayleywcs_token','isolated-ui-fixture');localStorage.setItem('cayleywcs_user','admin');if(!localStorage.getItem('wcs.program.selected'))localStorage.setItem('wcs.program.selected','local-directory-check');
window.pickerCalls=[];window.pickerMode='cancel';window.nativePickerAvailable=typeof window.showDirectoryPicker==='function';
window.showDirectoryPicker=async options=>{
  window.pickerCalls.push({id:options.id,mode:options.mode,activation:navigator.userActivation.isActive});
  if(window.pickerMode==='cancel')throw new DOMException('cancelled','AbortError');
  if(window.pickerMode==='denied')return {kind:'directory',name:'Denied',queryPermission:async()=> 'prompt',requestPermission:async()=> 'denied'};
  if(window.pickerMode==='disk-full')return {kind:'directory',name:'Full',queryPermission:async()=> 'granted',getDirectoryHandle:async()=>{throw new Error('disk full')}};
  return (await navigator.storage.getDirectory()).getDirectoryHandle('LocalPrograms',{create:true});
};'''
def new_page(browser):
    context=browser.new_context(viewport={'width':1440,'height':1100})
    context.route(BASE+'/api/**',api);context.add_init_script(INIT)
    page=context.new_page();page.on('pageerror',lambda e:ERRORS.append(str(e)))
    page.goto(BASE+'/#/task');expect(page.get_by_label('打开程序',exact=True)).to_have_value(PROGRAM['id'])
    expect(page.get_by_role('button',name='保存',exact=True)).to_be_enabled()
    return context,page
def save_button(page):return page.get_by_role('button',name='保存',exact=True).or_(page.get_by_role('button',name='保存 *',exact=True))
def screenshot(page,name):page.screenshot(path=str(OUT/(PREFIX+name+'.png')),full_page=True)

try:
    with sync_playwright() as p:
        browser=p.chromium.launch(headless=True,executable_path=os.environ.get('WCS_HEADLESS_EXECUTABLE',r'C:/Users/57428/AppData/Local/ms-playwright/chromium_headless_shell-1228/chrome-headless-shell-win64/chrome-headless-shell.exe'))
        try:
            context,page=new_page(browser)
            check('Browser supports native directory picker in this secure origin',page.evaluate('window.isSecureContext && window.nativePickerAvailable'))
            page.get_by_role('button',name='工程设置',exact=True).click()
            expect(page.get_by_label('选择本机保存目录',exact=True)).to_contain_text('未选择本机保存目录')
            check('Settings show local folder selection without a default container path','wcsdata' not in page.locator('body').inner_text())
            screenshot(page,'settings-unselected');page.get_by_role('button',name='完成',exact=True).click()
            save_button(page).click();page.wait_for_timeout(100)
            check('Cancelling the first native picker sends no server save',len(SAVES)==0)
            check('No custom server-directory dialog remains',page.get_by_role('dialog',name='选择保存目录',exact=True).count()==0)
            page.evaluate("window.pickerMode='select'")
            page.get_by_label('选择保存目录',exact=True).click()
            expect(save_button(page)).to_be_enabled()
            check('Folder picker requests read/write during user activation',page.evaluate("window.pickerCalls.at(-1).mode==='readwrite' && window.pickerCalls.at(-1).activation"))
            save_button(page).click();expect(page.get_by_role('status')).to_contain_text('工程已保存到本机')
            actual=page.evaluate('''async name=>{const p=await (await navigator.storage.getDirectory()).getDirectoryHandle('LocalPrograms');const d=await p.getDirectoryHandle(name);return {js:await(await(await d.getFileHandle('program.js')).getFile()).text(),xml:await(await(await d.getFileHandle('steps.xml')).getFile()).text()}}''',PROGRAM['name'])
            check('Both JS and XML are actually written into the selected program folder',actual=={'js':project_files()['program.js'],'xml':project_files()['steps.xml']})
            check('Existing program identity and internal runtime directory are retained',SAVES[-1]['id']==PROGRAM['id'] and SAVES[-1]['directory']=='legacy/line1')
            screenshot(page,'saved-locally')
            page.locator('.node').first.click();page.locator('textarea.code').fill('task.count = 7;')
            save_button(page).click();expect(page.get_by_role('status')).to_contain_text('工程已保存到本机')
            latest=page.evaluate('''async()=>{const d=await(await(await navigator.storage.getDirectory()).getDirectoryHandle('LocalPrograms')).getDirectoryHandle('本机程序');return(await(await d.getFileHandle('program.js')).getFile()).text()}''')
            check('Subsequent saves update the same local source files','task.count = 7;' in latest and len(SAVES)==2)
            page.reload();expect(page.get_by_label('打开程序',exact=True)).to_have_value(PROGRAM['id']);expect(save_button(page)).to_be_enabled()
            page.get_by_role('button',name='工程设置',exact=True).click();expect(page.get_by_label('选择本机保存目录',exact=True)).to_contain_text('LocalPrograms/本机程序/')
            screenshot(page,'settings-remembered');page.get_by_role('button',name='完成',exact=True).click()
            save_button(page).click();expect(page.get_by_role('status')).to_contain_text('工程已保存到本机')
            check('Directory handle survives a page reload through IndexedDB',page.evaluate('window.pickerCalls.length')==0 and len(SAVES)==3)
            page.get_by_label('选择保存目录',exact=True).click();page.wait_for_timeout(100)
            check('Cancelling re-selection keeps the prior local directory',page.get_by_label('选择保存目录',exact=True).get_attribute('title')=='LocalPrograms/本机程序/')
            helper=page.evaluate('''async moduleUrl=>{
              const m=await import(moduleUrl),root=await navigator.storage.getDirectory(),parent=await root.getDirectoryHandle('transaction-tests',{create:true});
              const files={'program.js':'old-js','steps.xml':'<WcsProject main="tx" schema="1"/>'};await m.writeLocalProject(parent,'Tx','tx',files);
              let injected=false;
              const wrapped=new Proxy(parent,{get(t,k){if(k==='getDirectoryHandle')return async(...a)=>{const dir=await t.getDirectoryHandle(...a);return new Proxy(dir,{get(d,p){if(p==='getFileHandle')return async(file,...b)=>{const h=await d.getFileHandle(file,...b);return new Proxy(h,{get(f,key){if(key==='createWritable')return async()=>{const stream=await f.createWritable();if(file==='steps.xml'&&!injected){const close=stream.close.bind(stream);stream.close=async()=>{injected=true;throw new Error('injected second-file commit failure')}}return stream};const v=f[key];return typeof v==='function'?v.bind(f):v}})};const v=d[p];return typeof v==='function'?v.bind(d):v}})};const v=t[k];return typeof v==='function'?v.bind(t):v}});
              let failed=false;try{await m.writeLocalProject(wrapped,'Tx','tx',{'program.js':'new-js','steps.xml':'<WcsProject main="tx" schema="1"><new/></WcsProject>'})}catch{failed=true}
              const dir=await parent.getDirectoryHandle('Tx'),after={};for(const n of ['program.js','steps.xml'])after[n]=await(await(await dir.getFileHandle(n)).getFile()).text();
              let collision=false;try{await m.writeLocalProject(parent,'Tx','other',{'program.js':'other','steps.xml':'<WcsProject main="other"/>'})}catch{collision=true}
              let malformed=false;try{await m.writeLocalProject(parent,'Tx','tx',{'program.js':'bad','steps.xml':'<WcsProject main="wrong"/>'})}catch{malformed=true}
              let invalidNames=0;for(const name of ['../outside','CON','a/b','name.','nul.txt'])try{m.localProjectName(name)}catch{invalidNames++}
              return {failed,injected,restored:JSON.stringify(after)===JSON.stringify(files),collision,malformed,invalidNames};
            }''',HELPER)
            check('A failed second-file commit restores both original files',helper['failed'] and helper['injected'] and helper['restored'])
            check('Other same-name projects cannot be overwritten',helper['collision'])
            check('Mismatched generated file pairs are rejected',helper['malformed'])
            check('Invalid or reserved folder names are rejected',helper['invalidNames']==5)
            context.close()
            context,denied=new_page(browser);denied.evaluate("window.pickerMode='denied'");before=len(SAVES);save_button(denied).click()
            expect(denied.get_by_role('alert')).to_contain_text('尚未允许写入')
            check('Permission denial leaves the server program untouched',len(SAVES)==before)
            screenshot(denied,'permission-denied');context.close()
            context,full=new_page(browser);full.evaluate("window.pickerMode='disk-full'");before=len(SAVES);save_button(full).click()
            expect(full.get_by_role('alert')).to_contain_text('后台运行副本已保存，但本机工程保存失败')
            check('A local disk failure is not reported as a complete save',len(SAVES)==before+1 and full.get_by_role('status').count()==0)
            save_button(full).click();expect(full.get_by_role('alert')).to_contain_text('本机工程保存失败')
            check('Retry after local failure retains the same program ID',SAVES[-1]['id']==SAVES[-2]['id']==PROGRAM['id'])
            screenshot(full,'local-write-failure');context.close()
            context,unsupported=new_page(browser);unsupported.evaluate('window.showDirectoryPicker=undefined');before=len(SAVES);save_button(unsupported).click()
            expect(unsupported.get_by_role('alert')).to_contain_text('Chrome 或 Edge')
            check('Unsupported browsers get an actionable message without a server save',len(SAVES)==before)
            context.close()
            context,created=new_page(browser);created.get_by_role('button',name='新建',exact=True).click()
            created.get_by_label('程序名称',exact=True).fill('新建本机工程');created.evaluate("window.pickerMode='select'")
            created.get_by_label('选择本机保存目录',exact=True).click();expect(created.get_by_label('选择本机保存目录',exact=True)).to_contain_text('LocalPrograms/新建本机工程/')
            created.get_by_role('button',name='完成',exact=True).click();save_button(created).click();expect(created.get_by_role('status')).to_contain_text('工程已保存到本机')
            check('A new program saves to the chosen local folder on its first save',SAVES[-1]['id']=='' and PROGRAM['id']=='local-directory-created')
            created.reload();expect(created.get_by_label('打开程序',exact=True)).to_have_value(PROGRAM['id']);expect(save_button(created)).to_be_enabled()
            created.get_by_role('button',name='工程设置',exact=True).click();expect(created.get_by_label('选择本机保存目录',exact=True)).to_contain_text('LocalPrograms/新建本机工程/')
            check('First-save directory is remembered under the newly assigned program ID')
            screenshot(created,'new-program-directory');context.close()
            check('No unmocked WCS API requests',not UNEXPECTED);check('No JavaScript page errors',not ERRORS)
        finally:browser.close()
finally:
    (OUT/(PREFIX+'checks.json')).write_text(json.dumps({'taskId':'TASK-20261116-1FDC56F8','origin':BASE,'passed':len(CHECKS),'checks':CHECKS,'pageErrors':ERRORS,'unexpectedRequests':UNEXPECTED,
       'productionWrites':False,'nativeDesktopInputUsed':False,'fileWrites':'real FileSystemDirectoryHandle/OPFS in disposable browser profile','nativePicker':'API contract stub; OS dialog not opened'},ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({'passed':len(CHECKS),'pageErrors':len(ERRORS),'unexpectedRequests':len(UNEXPECTED)}))
