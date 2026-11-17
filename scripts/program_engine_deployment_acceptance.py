"""Verify an explicitly authorized deployment using newly created in-memory simulators only.

Requires WCS_TEST_USERNAME and WCS_TEST_PASSWORD. Existing devices/configuration are never
modified. Test programs, parameters and history remain for inspection; own connections close.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--container', required=True)
    parser.add_argument('--hold-seconds', type=int, default=60)
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    token = ''
    prefix = 'JS_ACCEPT_' + uuid.uuid4().hex[:8]
    evidence = dict(prefix=prefix, startedAt=time.time(), checks=[], samples=[],
                    apps=[], programs=[], runs=[], peakConcurrentLeases=0, result='FAIL')

    def envelope(path, body=None):
        req = urllib.request.Request(args.base_url.rstrip('/') + path,
            data=json.dumps(body or {}, ensure_ascii=False).encode(), headers={
                'Content-Type': 'application/json', **({'Authorization': 'Bearer ' + token} if token else {})})
        try:
            response = urllib.request.urlopen(req, timeout=25)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            return json.load(response)

    def call(path, body=None):
        result = envelope(path, body)
        assert result.get('isSuccess'), (path, result.get('code'), result.get('errorMessage'))
        return result['data']

    def check(name, condition):
        assert condition, name
        evidence['checks'].append(name)
        print('PASS', name, flush=True)

    def save(nodes, name):
        result = call('/program/save', dict(name=prefix + ' ' + name, definition=dict(nodes=nodes)))
        evidence['programs'].append(result['id'])
        return result

    def start(program, parameters=None):
        result = call('/program/start', dict(programId=program['id'], requestId=str(uuid.uuid4()), parameters=parameters or {}))
        evidence['runs'].append(result['id'])
        return result['id']

    def detail(run):
        return call('/program/detail', dict(runId=run))

    def until(run, predicate, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            result = detail(run)
            if predicate(result):
                return result
            if result.get('finished_at'):
                raise AssertionError((run, result['state'], result.get('error_code'), result.get('message')))
            time.sleep(.1)
        raise AssertionError((run, 'timed out waiting for expected runtime state'))

    def end(run):
        return until(run, lambda result: result.get('finished_at'))

    def node(id, type, **fields):
        return dict(id=id, type=type, **fields)

    def expr(value):
        return dict(expr=value)

    def control(run, action):
        return call('/program/control', dict(runId=run, action=action))

    def simulator(index):
        app = call('/application/create', dict(app_code=prefix + '_' + str(index), app_name='JS编排验收模拟器 ' + str(index),
            direction='downstream', device_type='conveyor', enabled=True, conn_params={}, heartbeat_interval_ms=500))
        evidence['apps'].append(app['id'])
        protocol = call('/protocol/create', dict(app_id=app['id'], protocol_code=prefix + '_P' + str(index),
            protocol_name='JS验收输送线协议', protocol_type='sim', status='enabled', data_format={}, transport_template={}))
        # Explicit conveyor contract, matching the simulator and V17 typed seed contract.
        fields = [('WCS_Heart', 0, 1), ('cmd_DestStation', 1, 32767), ('cmd_TaskNum', 1, 65534),
            ('cmd_Start', 0, 1), ('cmd_ResetFault', 0, 1), ('PLC_Heart', 0, 1),
            ('status_Mode', 0, 4), ('status_Task', 0, 2), ('status_TaskNum', 0, 65534),
            ('status_Position', 0, 32767), ('status_Occupied', 0, 1), ('status_ErrorCode', 0, 32767)]
        for order, (field, minimum, maximum) in enumerate(fields):
            response = field.startswith('status_') or field == 'PLC_Heart'
            business = field.startswith('status_') or field == 'cmd_DestStation'
            unsigned = field in ('cmd_TaskNum', 'status_TaskNum')
            constraints = dict(min=minimum, max=maximum)
            if field in ('WCS_Heart', 'PLC_Heart', 'cmd_Start', 'cmd_ResetFault', 'status_Mode', 'status_Task', 'status_Occupied'):
                constraints['enum'] = list(range(minimum, maximum + 1))
            if field == 'cmd_TaskNum': constraints['reserved_values'] = [0, 65535]
            call('/protocol/point/create', dict(protocol_id=protocol['id'], field_name=field, symbol_name=field,
                address=field, data_type='UINT' if unsigned else 'INT', logical_type='UINT16' if unsigned else 'INT16',
                template_code='conveyor', template_version=1, direction='response' if response else 'request',
                point_scope='business' if business else 'internal', operation=('result' if response else 'dispatch') if business else 'control',
                required=True, nullable=False, constraints=constraints, default_value=None, scale=1, sort=order))
        protocol = call('/protocol/detail', dict(id=protocol['id']))
        protocol = call('/protocol/publish', dict(id=protocol['id'], row_version=protocol['row_version']))
        app.update(protocol_id=protocol['id'], protocol_revision_id=protocol['published_revision_id'])
        app = call('/application/update', app)
        assert protocol['protocol_type'] == 'sim' and not app['conn_params']
        call('/connection/open', dict(id=app['id']))
        return app

    def move(app, id='move', destination=9):
        return node(id, 'PROTOCOL', appId=app['id'], revisionId=app['protocol_revision_id'], operation='execute',
                    timeoutMs=15000, inputs=dict(cmd_DestStation=destination), outputs=dict(status_Position='task.position'))

    try:
        token = call('/login', dict(user_name=os.environ['WCS_TEST_USERNAME'], password=os.environ['WCS_TEST_PASSWORD']))['access_token']
        app = simulator(1)
        catalog = call('/program/protocols')
        check('new simulator has published available protocol', any(p['app_id'] == app['id'] and p['available'] for p in catalog))
        protocol_program = save([move(app)], '同应用串行')
        one, two = start(protocol_program), start(protocol_program)
        waiting = until(two, lambda r: r['state'] == 'waiting_application')
        check('second task waits while the same application is owned', len(detail(one)['leases']) == 1 and not waiting['leases'])
        finished = [end(one), end(two)]
        check('serialized protocol tasks return actual destination 9', all(r['state'] == 'completed' and r['parameters']['position'] == 9 for r in finished))
        check('protocol results recorded and application leases released', all(not r['leases'] and any(e['event_type'] == 'protocolResult' for e in r['events']) for r in finished))

        paused = start(save([move(app), node('after', 'SET', target='task.after', value=True)], '协议中暂停'))
        until(paused, lambda r: bool(r['leases']))
        control(paused, 'pause')
        settled = until(paused, lambda r: r['state'] == 'paused')
        check('protocol pause drains handshake and gates next node', not settled['leases'] and 'after' not in settled['parameters'])
        control(paused, 'resume')
        resumed = end(paused)
        check('resume completes the gated next node', resumed['state'] == 'completed' and resumed['parameters']['after'] is True)

        key = 'accept_' + uuid.uuid4().hex[:8]
        evidence['systemParameter'] = key
        parameter = lambda scope, name, value, version: call('/program/parameter/save', dict(scopeId=scope, name=name, type='number', value=value, version=version))
        parameter('system', key, 1, 0)
        parameter('system', key, 2, 1)
        conflict = envelope('/program/parameter/save', dict(scopeId='system', name=key, type='number', value=99, version=1))
        check('system parameter stale write returns 409', conflict['code'] == 409 and not conflict['isSuccess'])
        child = save([node('child_script', 'SCRIPT', script='task.answer = task.x * 2;', children=[
            node('child_nested', 'SET', target='task.nested', value=True)])], '嵌套子程序')
        parameter(child['id'], 'x', 3, 0)
        flow = save([
            node('init', 'SET', target='task.count', value=0),
            node('while', 'WHILE', condition='task.count < 2', children=[node('inc', 'SET', target='task.count', value=expr('task.count + 1'))]),
            node('repeat', 'REPEAT', condition='task.count >= 3', children=[node('inc_again', 'SET', target='task.count', value=expr('task.count + 1'))]),
            node('if', 'IF', condition='task.base < 0', children=[], branches=[
                node('elseif', 'ELSEIF', condition='task.base === 7', children=[node('matched', 'SET', target='task.branch', value='elseif')]),
                node('else', 'ELSE', children=[node('other', 'SET', target='task.branch', value='else')])]),
            node('call', 'CALL', programId=child['id'], inputs=dict(x=expr('task.base + system.' + key)), outputs=dict(answer='task.answer', nested='task.nested')),
            node('outer_script', 'SCRIPT', script='task.calculated = task.answer + task.count;', children=[node('inner_script', 'SCRIPT', script='task.scriptNested = true;')]),
            node('condition_wait', 'WAIT', condition='task.calculated === 21', timeoutMs=1000),
            node('system_set', 'SET', target='system.' + key, value=expr('system.' + key + ' + 1'))], '完整控制流与参数')
        parameter(flow['id'], 'base', 5, 0)
        result = end(start(flow, dict(base=7)))
        p = result['parameters']
        check('SET IF ELSEIF WHILE REPEAT WAIT CALL and nested SCRIPT execute', result['state'] == 'completed' and
              p['count'] == 3 and p['branch'] == 'elseif' and p['answer'] == 18 and p['calculated'] == 21 and p['nested'] and p['scriptNested'])
        stored = call('/program/parameters', dict(scopeId=flow['id']))
        check('run parameter override leaves program default intact', p['base'] == 7 and next(v for v in stored if v['name'] == 'base')['value'] == 5)
        stored = call('/program/parameters', dict(scopeId='system'))
        check('runtime SET persists typed system parameter', next(v for v in stored if v['name'] == key)['value'] == 3)

        call('/simulator/inject-fault', dict(appId=app['id'], code=18))
        failed = start(protocol_program)
        result = end(failed)
        check('application error code 18 is returned unchanged', result['state'] == 'failed' and result['error_code'] == '18' and result['error_source'] == 'application')
        call('/simulator/reset', dict(appId=app['id'], code=0))
        call('/program/release-app', dict(appId=app['id'], runId=failed))
        check('simulator reconciliation releases application lease', not detail(failed)['leases'])

        apps = [app] + [simulator(i) for i in range(2, 11)]
        stress = [save([node('count', 'SET', target='task.round', value=0), node('ready', 'WAIT', durationMs=5000),
            node('loop', 'WHILE', condition='task.round < 1000', children=[move(a),
                node('round', 'SET', target='task.round', value=expr('task.round + 1')),
                node('tick', 'WAIT', durationMs=300)])], '10任务并发 ' + str(i + 1)) for i, a in enumerate(apps)]
        parallel = [start(p) for p in stress]
        for run in parallel:
            until(run, lambda r: r['current_node'] == 'ready')
        processes = subprocess.check_output(['docker', 'top', args.container], text=True)
        evidence['nodeProcesses'] = sum('wcs-runtime-' in line and 'node' in line for line in processes.splitlines())
        check('ten concurrent tasks have ten isolated Node processes', evidence['nodeProcesses'] == 10)
        names = subprocess.check_output(['docker', 'exec', args.container, 'sh', '-c',
            'for t in /proc/[0-9]*/task/[0-9]*/comm; do cat "$t" 2>/dev/null; done'], text=True)
        workers = [name for name in names.splitlines() if re.fullmatch(r'wcs-program-\d+', name)]
        evidence['javaPlatformWorkers'] = workers
        check('ten dedicated Java platform task threads exist', len(workers) == 10)
        rejected = envelope('/program/start', dict(programId=stress[0]['id'], requestId=str(uuid.uuid4())))
        check('eleventh task rejected with 429 and no queue', rejected['code'] == 429 and not rejected['isSuccess'])
        control(parallel[0], 'pause')
        paused = until(parallel[0], lambda r: r['state'] == 'paused')
        time.sleep(.3)
        check('WAIT pause preserves current node and parameters', detail(parallel[0])['current_node'] == 'ready' and paused['parameters']['round'] == 0)
        control(parallel[0], 'resume')
        deadline = time.monotonic() + args.hold_seconds
        while time.monotonic() < deadline:
            details = [detail(run) for run in parallel]
            assert all(not r.get('finished_at') for r in details), 'A concurrent task exited early'
            leases = [lease['app_id'] for r in details for lease in r['leases']]
            assert len(leases) == len(set(leases)), 'Application was concurrently owned twice'
            evidence['peakConcurrentLeases'] = max(evidence['peakConcurrentLeases'], len(leases))
            sample = json.loads(subprocess.check_output(['docker', 'stats', '--no-stream', '--format', '{{json .}}', args.container], text=True))
            sample['activeRuns'] = len(details)
            sample['applicationLeases'] = len(leases)
            sample['timestamp'] = time.time()
            evidence['samples'].append(sample)
            time.sleep(.25)
        check('ten tasks stay active throughout resource sampling', len(evidence['samples']) > 0)
        check('different application protocols execute concurrently', evidence['peakConcurrentLeases'] >= 2)
        progress = [detail(run)['parameters'].get('round', 0) for run in parallel]
        evidence['completedProtocolRounds'] = progress
        check('all ten tasks exchange real simulator data repeatedly', all(n >= 2 for n in progress))
        for run in parallel: control(run, 'stop')
        stopped = [end(run) for run in parallel]
        check('all workers stop after protocol cleanup and release leases', all(r['state'] == 'cancelled' and not r['leases'] for r in stopped))
        alive = end(start(save([node('alive', 'SCRIPT', script='task.answer = 6 * 7;')], '并发后容量回收')))
        check('runtime capacity reusable after ten workers stop', alive['state'] == 'completed' and alive['parameters']['answer'] == 42)
        check('retired queue API returns 404', envelope('/task/create')['code'] == 404)
        evidence['result'] = 'PASS'
    finally:
        for run in evidence['runs']:
            try:
                if not detail(run).get('finished_at'): control(run, 'stop')
            except Exception: pass
        cleanup_errors = []
        for app in evidence['apps']:
            try:
                call('/connection/close', dict(id=app))
            except Exception as error:
                cleanup_errors.append(dict(appId=app, error=str(error)))
        evidence['cleanupErrors'] = cleanup_errors
        if cleanup_errors: evidence['result'] = 'FAIL'
        evidence['finishedAt'] = time.time()
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding='utf-8')
    assert evidence['result'] == 'PASS'


if __name__ == '__main__':
    main()
