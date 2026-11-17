"""Disposable real WCS backend for write/execute UI regression, isolated from devices."""
import argparse
import json
import secrets
import subprocess
from datetime import datetime, timezone
from pathlib import Path

TASK='TASK-20261115-38A51339'
NETWORK='wcs-ui-regression-38a51339'
NAMES=['wcs-ui-regression-frontend','wcs-ui-regression-backend','wcs-ui-regression-redis','wcs-ui-regression-postgres']
def docker(*args):
    p=subprocess.run(['docker',*args],capture_output=True,text=True,encoding='utf-8')
    if p.returncode: raise RuntimeError(p.stderr)
    return p.stdout.strip()
def inspect(name):
    return json.loads(docker('inspect',name))[0]
def labels():return ['--label','com.cayleywcs.task='+TASK]
def start():
    image=inspect('cayleywcs-backend')['Config']['Image']
    frontend=inspect('cayleywcs-frontend')['Config']['Image']
    docker('network','create','--label','com.cayleywcs.task='+TASK,NETWORK)
    password=secrets.token_urlsafe(24)
    docker('run','-d','--name',NAMES[3],*labels(),'--network',NETWORK,'--memory','768m','--tmpfs','/var/lib/postgresql/data:rw,size=512m','-e','POSTGRES_DB=wcs_ui_regression','-e','POSTGRES_USER=wcs_ui','-e','POSTGRES_PASSWORD='+password,'postgres:17')
    docker('run','-d','--name',NAMES[2],*labels(),'--network',NETWORK,'--memory','128m','redis:7.4')
    # Health is polled by the caller before it accesses the backend.
    docker('run','-d','--name',NAMES[1],*labels(),'--network',NETWORK,'--memory','3g','--cpus','2','--init','--pids-limit','512','--tmpfs','/root/wcsdata/agv-script:rw,size=64m','-p','127.0.0.1:20028:20021',
        '-e','CAYLEYWCS_DATASOURCE_URL=jdbc:postgresql://'+NAMES[3]+':5432/wcs_ui_regression?stringtype=unspecified',
        '-e','CAYLEYWCS_DB_USER=wcs_ui','-e','CAYLEYWCS_DB_PASSWORD='+password,
        '-e','CAYLEYWCS_REDIS_HOST='+NAMES[2],'-e','CAYLEYWCS_REDIS_PORT=6379',
        '-e','CAYLEYWCS_JWT_SECRET='+secrets.token_urlsafe(48),'-e','JAVA_TOOL_OPTIONS=-Xms256m -Xmx768m -Xss1m',
        '-e','CAYLEYWCS_PROGRAM_ROOT=/root/wcsdata/agv-script','-e','SPRING_PROFILES_ACTIVE=simulator',image)
    docker('run','-d','--name',NAMES[0],*labels(),'--network',NETWORK,'--memory','256m','-p','127.0.0.1:5202:80',
        '-e','CAYLEYWCS_BACKEND_HOST='+NAMES[1],'-e','CAYLEYWCS_BACKEND_PORT=20021',frontend)
    print(json.dumps({'taskId':TASK,'frontend':'http://127.0.0.1:5202','backend':'http://127.0.0.1:20028','backendImage':image,'frontendImage':frontend,'productionDataCopied':False}))
def clean():
    protected_names=['cayleywcs-frontend','cayleywcs-backend','cayleywcs-postgres','cayleywcs-redis']
    protected_before={name:inspect(name)['Id'] for name in protected_names}
    removed=[]
    for name in NAMES:
        state=inspect(name)
        if state['Config']['Labels'].get('com.cayleywcs.task')!=TASK:raise RuntimeError('Refusing to remove unowned container '+name)
        docker('rm','-f',name)
        removed.append({'name':name,'id':state['Id']})
    state=json.loads(docker('network','inspect',NETWORK))[0]
    if state['Labels'].get('com.cayleywcs.task')!=TASK:raise RuntimeError('Unowned network')
    docker('network','rm',NETWORK)
    remaining=docker('ps','-a','--filter','label=com.cayleywcs.task='+TASK,'--format','{{.Names}}').splitlines()
    remaining_networks=docker('network','ls','--filter','label=com.cayleywcs.task='+TASK,'--format','{{.Name}}').splitlines()
    preserved=protected_before=={name:inspect(name)['Id'] for name in protected_names}
    receipt={'taskId':TASK,'completedAtUtc':datetime.now(timezone.utc).isoformat(),'removedContainers':removed,
        'removedNetwork':NETWORK,'remainingTaskContainers':remaining,'remainingTaskNetworks':remaining_networks,
        'productionContainersUnchanged':preserved,'persistentVolumesCreated':False}
    target=Path(__file__).resolve().parents[1]/'docs/deployments/2026-11-15-industrial-ui-background-cleanup.json'
    target.write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
    if remaining or remaining_networks or not preserved:raise RuntimeError('Cleanup verification failed; see receipt')
    print('Removed only the task-scoped regression containers and volatile data')
    print('Remaining task containers: 0; remaining task networks: 0; production WCS containers unchanged')
if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('action',choices=['start','clean'])
    (start if parser.parse_args().action=='start' else clean)()
