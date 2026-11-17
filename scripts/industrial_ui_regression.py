"""Exercise real API/runtime contracts used by the redesigned UI on the isolated fixture."""
import json
import os
import time
import uuid
from pathlib import Path
from urllib.request import Request,urlopen
from urllib.error import HTTPError
import subprocess

ROOT=Path(__file__).resolve().parents[1]
BASE='http://127.0.0.1:5202/api'
TOKEN=''
CHECKS=[]
def api(endpoint,body=None,success=True):
    req=Request(BASE+endpoint,data=json.dumps(body or {}).encode(),headers={'Content-Type':'application/json',**({'Authorization':'Bearer '+TOKEN} if TOKEN else {})})
    try:
        with urlopen(req,timeout=25) as r:data=json.load(r)
    except HTTPError as e:data=json.load(e)
    if success and not data.get('isSuccess'):raise AssertionError(endpoint+': '+str(data.get('errorMessage')))
    return data['data'] if success else data
def check(name,condition):
    if not condition:raise AssertionError(name)
    CHECKS.append(name);print('PASS '+name,flush=True)
def until(run,predicate,timeout=20):
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        r=api('/program/detail',{'runId':run})
        if predicate(r):return r
        time.sleep(.12)
    raise AssertionError('Run did not reach expected state: '+str(r.get('state')))
def start(p):return api('/program/start',{'programId':p['id'],'requestId':str(uuid.uuid4())})
def control(r,action):return api('/program/control',{'runId':r,'action':action})
def save(name,nodes):
    previous=next((p for p in api('/program/list') if p['name']==name and p.get('project_path')=='UI_REGRESSION/'+name),None)
    return api('/program/save',{**({'id':previous['id']} if previous else {}),'name':name,'directory':'UI_REGRESSION','definition':{'nodes':nodes}})
def identity():return str(uuid.uuid4())
def node(t,label,**kw):return {'id':identity(),'type':t,'label':label,**kw}
def without_ids(value):
    if isinstance(value,list):return [without_ids(v) for v in value]
    if isinstance(value,dict):return {k:without_ids(v) for k,v in value.items() if k not in ('id','programId')}
    return value
def main():
    global TOKEN
    inspect=json.loads(subprocess.check_output(['docker','inspect','wcs-ui-regression-backend'],text=True))[0]
    check('Writes target only the disposable task-owned backend',inspect['Config']['Labels'].get('com.cayleywcs.task')=='TASK-20261115-38A51339')
    TOKEN=api('/login',{'user_name':os.environ['WCS_TEST_USERNAME'],'password':os.environ['WCS_TEST_PASSWORD']})['access_token']
    scope='system';name='ui_regression_value'
    previous=next((p for p in api('/program/parameters',{'scopeId':scope}) if p['name']==name),None)
    if previous:api('/program/parameter/delete',{'scopeId':scope,'name':name,'version':previous['version']})
    api('/program/parameter/save',{'scopeId':scope,'name':name,'type':'number','value':7,'version':0})
    item=next(p for p in api('/program/parameters',{'scopeId':scope}) if p['name']==name)
    check('System parameter create preserves numeric type',item['value']==7 and item['value_type']=='number')
    api('/program/parameter/save',{'scopeId':scope,'name':name,'type':'number','value':8,'version':item['version']})
    conflict=api('/program/parameter/save',{'scopeId':scope,'name':name,'type':'number','value':9,'version':item['version']},False)
    check('Stale parameter edits report version conflict',not conflict['isSuccess'] and conflict['code']==409)
    child=save('界面回归_子程序',[node('SET','子程序计算',target='task.output',value={'expr':'task.input + 2'})])
    repeat=node('REPEAT','循环送料',repeatMode='count',repeatCount=3,children=[
        node('WAIT','等待输送完成',durationMs=250),node('SET','记录周期',target='task.count',value={'expr':'task.count + 1'})])
    branch=node('IF','判断循环结果',condition='task.count === 3',children=[
        node('CALL','成品入库',programId=child['id'],inputs={'input':{'expr':'task.count'}},outputs={'output':'task.answer'})],branches=[
            node('ELSE','异常处理',children=[node('SCRIPT','记录异常',script='task.unexpected = true;')])])
    main=save('界面回归_程序树',[node('SET','初始化参数',target='task.count',value=0),repeat,branch,node('SCRIPT','记录完成',script='task.finished = true;')])
    station=next((p for p in api('/program/parameters',{'scopeId':main['id']}) if p['name']=='station'),None)
    api('/program/parameter/save',{'scopeId':main['id'],'name':'station','type':'string','value':'AP0','version':station['version'] if station else 0})
    project=api('/program/project',{'programId':main['id']})
    check('Save returns paired executable JS and XML steps','await wcs.step(' in project['files']['program.js'] and '<WcsProject' in project['files']['steps.xml'])
    exported=api('/program/export',{'programId':main['id']})
    imported=api('/program/import',{'archive':exported['content'],'directory':'UI_REGRESSION'})
    check('ZIP export/import restores the node tree with fresh identities',imported['id']!=main['id'] and without_ids(imported['definition'])==without_ids(main['definition']))
    finite=start(main);done=until(finite['id'],lambda r:r.get('finished_at'))
    check('Counted loops, conditions, nested CALL and SCRIPT finish correctly',done['state']=='completed' and done['parameters'].get('count')==3 and done['parameters'].get('answer')==5 and done['parameters'].get('finished') is True and not done['parameters'].get('unexpected'))
    endless=save('界面回归_暂停恢复',[node('SET','初始化计数',target='task.count',value=0),node('REPEAT','一直重复',repeatMode='forever',children=[node('SET','循环计数',target='task.count',value={'expr':'task.count + 1'}),node('WAIT','等待检查点',durationMs=200)])])
    r=start(endless);rid=r['id'];until(rid,lambda r:r.get('parameters',{}).get('count',0)>=2)
    control(rid,'pause');paused=until(rid,lambda r:r['state']=='paused');time.sleep(.5)
    check('Pause preserves the current step and parameter values',api('/program/detail',{'runId':rid})['parameters']==paused['parameters'])
    control(rid,'resume');until(rid,lambda r:r.get('parameters',{}).get('count',0)>paused['parameters']['count'])
    check('Resume continues the existing run',True);control(rid,'stop')
    check('Stop reaches the cancelled terminal state',until(rid,lambda r:r.get('finished_at'))['state']=='cancelled')
    concurrent=save('界面回归_十任务',[node('WAIT','并发等待',durationMs=60000)])
    runs=[]
    try:
        for _ in range(10):runs.append(start(concurrent)['id'])
        for rid in runs:until(rid,lambda r:r['state']=='running')
        check('Ten independent runs are active simultaneously',len([r for r in api('/program/runs') if r['id'] in runs and not r.get('finished_at')])==10)
        overflow=api('/program/start',{'programId':concurrent['id'],'requestId':identity()},False)
        check('The eleventh run reports concurrency capacity',not overflow['isSuccess'])
    finally:
        for rid in runs:control(rid,'stop')
        for rid in runs:until(rid,lambda r:r.get('finished_at'))
    fail=save('界面回归_错误码',[node('WAIT','条件等待超时',condition='false',timeoutMs=250)])
    failed=start(fail);failed=until(failed['id'],lambda r:r.get('finished_at'))
    check('Error source and runtime code are returned for the UI',failed['state']=='failed' and failed['error_code']=='WAIT_TIMEOUT' and failed['error_source']=='engine')
    latest=next(p for p in api('/program/parameters',{'scopeId':scope}) if p['name']==name)
    api('/program/parameter/delete',{'scopeId':scope,'name':name,'version':latest['version']})
    check('Delete removes only the task-owned test parameter',not any(p['name']==name for p in api('/program/parameters',{'scopeId':scope})))
    receipt={'taskId':'TASK-20261115-38A51339','base':BASE,'productionWrites':False,'checks':CHECKS,'passed':len(CHECKS),'failed':0,'visualProgramId':main['id'],'pauseProgramId':endless['id'],'fixtureProjects':[main['id'],child['id'],imported['id'],endless['id'],concurrent['id'],fail['id']]}
    (ROOT/'docs/deployments/2026-11-15-industrial-ui-api-regression.json').write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
if __name__=='__main__':main()
