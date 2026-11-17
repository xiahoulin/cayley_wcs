"""Exercise a deployed WCS against a labelled Docker SRC simulator, never an existing device.

Credentials: WCS_TEST_USERNAME / WCS_TEST_PASSWORD. History is retained; the new connection closes.
Optional browser script receives credentials through environment only.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.parse
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--backend-container', required=True)
    parser.add_argument('--simulator-container', required=True)
    parser.add_argument('--output', required=True)
    parser.add_argument('--control-url', help='Optional loopback proxy for an internally networked simulator control port')
    parser.add_argument('--browser-script')
    args = parser.parse_args()
    containers = json.loads(subprocess.check_output(['docker', 'inspect', args.simulator_container, args.backend_container]))
    sim, backend = containers
    assert sim['Config']['Labels'].get('cayley.wcs.test') == 'seer-navigation'
    assert sim['Config']['Entrypoint'] == ['node']
    networks = set(sim['NetworkSettings']['Networks']) & set(backend['NetworkSettings']['Networks'])
    assert len(networks) == 1
    ip = sim['NetworkSettings']['Networks'][next(iter(networks))]['IPAddress']
    if args.control_url:
        address = urllib.parse.urlparse(args.control_url)
        assert address.scheme == 'http' and address.hostname in ('127.0.0.1', 'localhost', '::1')
        assert address.port and not address.username and not address.password
        control_url = args.control_url
    else:
        port = sim['NetworkSettings']['Ports']['19180/tcp'][0]
        assert port['HostIp'] == '127.0.0.1'
        control_url = 'http://127.0.0.1:' + port['HostPort']
    token, app, navigation_revision, opened = '', None, None, False
    prefix = 'NAV_ACCEPT_' + uuid.uuid4().hex[:8]
    evidence = dict(prefix=prefix, checks=[], runs=[], result='FAIL')

    def request(url, body, headers=None):
        with urllib.request.urlopen(urllib.request.Request(url, data=json.dumps(body).encode(),
                headers={'Content-Type': 'application/json', **(headers or {})}), timeout=20) as response:
            return json.load(response)

    def call(path, body=None):
        response = request(args.base_url.rstrip('/') + path, body or {}, {'Authorization': 'Bearer ' + token} if token else {})
        assert response.get('isSuccess'), (path, response.get('code'), response.get('errorMessage'))
        return response['data']

    def simset(**fields):
        return request(control_url, fields)

    def check(name, condition):
        assert condition, name
        evidence['checks'].append(name)
        print('PASS', name, flush=True)

    def detail(run):
        return call('/program/detail', dict(runId=run))

    def until(run, predicate, seconds=15):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            current = detail(run)
            if predicate(current):
                return current
            assert not current.get('finished_at'), (current['state'], current.get('error_code'), current.get('message'))
            time.sleep(.12)
        raise AssertionError('Timed out waiting for expected program state')

    def program(name, timeout=30000, station='AP17'):
        return call('/program/save', dict(name=prefix + ' ' + name, definition=dict(nodes=[
            dict(id='navigate', label='导航到 ' + station, type='PROTOCOL', appId=app['id'], revisionId=navigation_revision,
                 operation='execute', timeoutMs=timeout, navigationTimeoutMs=timeout, inputs=dict(nav_station=station),
                 outputs=dict(ret_code='task.ack'), completionOutputs=dict(arrived='task.arrived', current_station='task.station')),
            dict(id='after', label='到站后才执行', type='SET', target='task.after', value=True)])))

    def start(p):
        run = call('/program/start', dict(programId=p['id'], requestId=str(uuid.uuid4()), parameters={}))['id']
        evidence['runs'].append(run)
        return run

    def pending(run, name):
        time.sleep(.6)
        current = detail(run)
        check(name, not current['finished_at'] and current['current_node'] == 'navigate'
              and 'after' not in current['parameters'] and current['state'] == 'waiting_navigation')

    def recover(run):
        # Only our freshly created, isolated simulator is acknowledged/released.
        simset(task_status=4, current_station='AP17', target_id='AP17', vx=0, is_stop=True, error=0,
               statusSilent=False, silenceAfterApi=0)
        deadline = time.monotonic() + 75
        while call('/connection/state', dict(id=app['id']))['state'] != 'RUNNING':
            assert time.monotonic() < deadline, 'Simulator monitoring did not recover for cleanup'
            time.sleep(.2)
        state = call('/agv/navigation/state', dict(appId=app['id']))
        if state['lastCommand'] and state['lastCommand']['needsAcknowledgement']:
            call('/agv/navigation/acknowledge', dict(appId=app['id'], requestId=state['lastCommand']['requestId']))
        call('/program/release-app', dict(appId=app['id'], runId=run))

    try:
        token = call('/login', dict(user_name=os.environ['WCS_TEST_USERNAME'], password=os.environ['WCS_TEST_PASSWORD']))['access_token']
        simset(reset=True)
        app = call('/application/create', dict(app_code=prefix, app_name='仙工导航验收模拟器', direction='downstream',
            device_type='agv', adapter_type='seer_agv', enabled=True, heartbeat_interval_ms=500,
            conn_params=dict(ip=ip, statusPort=19204, navigationPort=19206, timeoutMs=1000)))
        evidence['appId'] = app['id']
        navigation_revision = call('/agv/navigation/enable', dict(appId=app['id']))['revisionId']
        assert app['conn_params']['ip'] == ip and not app['conn_params'].get('endpointRef')
        simset(reset=True)
        call('/connection/open', dict(id=app['id']))
        opened = True
        entries = [p for p in call('/program/protocols') if p['app_id'] == app['id']]
        catalog = next(p for p in entries if p['function_api'] == 3051)
        schemas = catalog['operation_schemas']
        check('four independent protocols keep native navigation receipt and WCS completion separate',
            len(entries) == 4 and {p['function_api'] for p in entries} == {3051, 1020, 1004, 1005}
            and {f['field_name'] for f in schemas['execute']['outputs']} == {'ret_code', 'err_msg'}
            and {f['field_name'] for f in schemas['execute']['completion_outputs']} ==
            {'arrived', 'task_status', 'target_id', 'current_station', 'is_stop'} and 'read' not in schemas)
        p = program('受理与到站分离', 120000)
        evidence['programId'] = p['id']
        navigation_state = call('/agv/navigation/state', dict(appId=app['id']))
        old_request = str(uuid.uuid4())
        call('/agv/navigation/send', dict(appId=app['id'], revisionId=navigation_revision,
            configurationEpoch=navigation_state['configurationEpoch'], requestId=old_request, stationName='CP18'))
        blocked = until(start(p), lambda r: r['finished_at'])
        check('old navigation lock blocks before send without retaining the new application lease',
            blocked['state'] == 'failed' and blocked['error_code'] == '409' and not blocked['leases']
            and simset()['commands'] == [dict(id='CP18')]
            and call('/agv/navigation/state', dict(appId=app['id']))['lastCommand']['needsAcknowledgement'])
        simset(reset=True)
        call('/agv/navigation/acknowledge', dict(appId=app['id'], requestId=old_request))
        run = start(p)
        until(run, lambda r: r['state'] == 'waiting_navigation')
        ack = call('/agv/navigation/state', dict(appId=app['id']))['lastCommand']
        check('13051 ret_code 0 means accepted, node remains pending', ack['status'] == 'accepted'
              and ack['response'] == dict(ret_code=0, err_msg='') and not detail(run)['finished_at'])
        if args.browser_script:
            subprocess.run(['node', args.browser_script], check=True, env={**os.environ,
                'WCS_TEST_TOKEN': token, 'WCS_TEST_PROGRAM': p['id'], 'WCS_TEST_RUN': run,
                'WCS_TEST_EVIDENCE': str(Path(args.output).parent)})
        simset(vx=0, is_stop=True)
        pending(run, 'obstacle stop with task_status 2 cannot finish node')
        simset(task_status=3)
        pending(run, 'device suspension keeps node waiting')
        simset(task_status=4)
        pending(run, 'completed navigation at the wrong station cannot finish node')
        simset(current_station='AP17', vx=.2)
        pending(run, 'is_stop true with nonzero velocity cannot finish node')
        call('/program/control', dict(runId=run, action='pause'))
        simset(vx=0)
        paused = until(run, lambda r: r['state'] == 'paused')
        check('pause drains current navigation and gates the next node', not paused['leases'] and 'after' not in paused['parameters'])
        call('/program/control', dict(runId=run, action='resume'))
        finished = until(run, lambda r: r['finished_at'])
        check('arrival then resume returns real outputs and executes next node', finished['state'] == 'completed'
            and finished['parameters'] == dict(ack=0, arrived=True, station='AP17', after=True))
        check('one navigation frame only; fresh status and alarm queries used', len(simset()['commands']) == 1
              and all(str(api) in simset()['queries'] for api in [1004, 1005, 1020, 1050]))

        simset(reset=True)
        run = start(p)
        until(run, lambda r: r['state'] == 'waiting_navigation')
        simset(task_status=5, error=52202, vx=0, is_stop=True)
        failed = until(run, lambda r: r['finished_at'])
        event = next(e for e in failed['events'] if e['event_type'] == 'protocolFailure')
        check('terminal native fault 52202 returns evidence and releases navigation ownership',
            failed['error_code'] == '52202' and failed['error_source'] == 'application'
            and not failed['leases'] and event['detail']['evidence']['feedback']['alarms']['errors']
            and not call('/agv/navigation/state', dict(appId=app['id']))['lastCommand']['needsAcknowledgement']
            and 'after' not in failed['parameters'])
        recover(run)

        simset(reset=True, mode='missing-station', target_id='CP18', current_station='CP18')
        run = start(program('原生告警元数据保留', station='APO'))
        missing = until(run, lambda r: r['finished_at'])
        event = next(e for e in missing['events'] if e['event_type'] == 'protocolFailure')
        feedback = event['detail']['evidence']['feedback']
        fault = feedback['alarms']['errors'][0]
        ack = call('/agv/navigation/state', dict(appId=app['id']))['lastCommand']
        check('missing station returns native 52701 with metadata instead of protocol 4222',
            missing['error_code'] == '52701' and missing['error_source'] == 'application'
            and not missing['leases'] and 'after' not in missing['parameters']
            and fault['code'] == 52701 and '52701' in fault and 'APO' in fault['desc']
            and 'timestamp' in fault and feedback['location']['current_station'] == 'CP18'
            and ack['response']['ret_code'] == 0 and not ack['needsAcknowledgement']
            and simset()['commands'] == [dict(id='APO')]
            and call('/connection/state', dict(id=app['id']))['state'] == 'RUNNING')
        simset(mode='hold', error=0)
        retry = start(program('修正站点后手动重新运行', station='AP0'))
        until(retry, lambda r: r['state'] == 'waiting_navigation')
        simset(task_status=4, target_id='AP0', current_station='AP0', vx=0, is_stop=True)
        retried = until(retry, lambda r: r['finished_at'])
        check('corrected AP0 manually reruns without acknowledging or releasing the failed run',
            retried['state'] == 'completed' and retried['parameters']['station'] == 'AP0'
            and not retried['leases'] and simset()['commands'] == [dict(id='APO'), dict(id='AP0')])

        simset(reset=True, mode='stale', target_id='AP17', current_station='AP17')
        run = start(program('拒绝误用上次到站', 1200))
        stale = until(run, lambda r: r['finished_at'])
        check('unchanged previous arrival is not mistaken for this command', stale['error_code'] == 'AGV_NAV_UNCONFIRMED'
              and stale['error_source'] == 'engine' and len(simset()['commands']) == 1 and bool(stale['leases']))
        simset(task_status=2, vx=0, is_stop=True)
        blocked = until(start(p), lambda r: r['finished_at'])
        check('still-active previous navigation blocks a manual rerun without sending another command',
            blocked['error_code'] == 'APPLICATION_RECONCILIATION_REQUIRED' and not blocked['leases']
            and blocked['finished_at'] - blocked['started_at'] < 10000
            and len(simset()['commands']) == 1 and any(
                e['event_type'] == 'protocolFailure' and e['detail']['evidence'].get('blockingRunId') == run
                for e in blocked['events']))
        recover(run)

        simset(reset=True, mode='reject')
        run = start(p)
        rejected = until(run, lambda r: r['finished_at'])
        check('3051 rejection returns native 60002 without waiting or retaining lease',
            rejected['error_code'] == '60002' and rejected['error_source'] == 'application' and not rejected['leases'])

        simset(reset=True)
        run = start(p)
        until(run, lambda r: r['state'] == 'waiting_navigation')
        # Start the outage on navigation sampling, before the background monitor can fail first.
        simset(silenceAfterApi=1020)
        silent = until(run, lambda r: r['finished_at'])
        failure = next(e['detail']['evidence'] for e in silent['events'] if e['event_type'] == 'protocolFailure')
        check('silent status reports precise API timeout and retains uncertain navigation without replay',
            silent['error_code'] == '4222' and silent['error_source'] == 'protocol'
            and failure['reason'] == 'TIMEOUT' and failure['api'] in [1004, 1005, 1020, 1050]
            and silent['leases'][0]['uncertain'] and len(simset()['commands']) == 1)
        deadline = time.monotonic() + 25
        disconnected = False
        while time.monotonic() < deadline:
            connection = call('/connection/state', dict(id=app['id']))
            if connection['state'] in ['DISCONNECTED', 'RECONNECTING', 'FAILED']:
                disconnected = True
            if disconnected:
                assert connection['state'] != 'RUNNING', 'TCP handshake alone falsely restored RUNNING'
            if connection['retryCount'] >= 2:
                break
            time.sleep(.15)
        check('TCP handshake without status data consumes retries and cannot report RUNNING',
            disconnected and connection['retryCount'] >= 2)
        simset(statusSilent=False, silenceAfterApi=0)
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            connection = call('/connection/state', dict(id=app['id']))
            if connection['state'] == 'RUNNING':
                break
            time.sleep(.15)
        check('fresh status alone restores monitoring without resending navigation',
            connection['state'] == 'RUNNING' and connection['retryCount'] == 0
            and connection['points'] and len(simset()['commands']) == 1)
        still_active = until(start(p), lambda r: r['finished_at'])
        check('restored communication cannot release a navigation that is still active',
            still_active['error_code'] == 'APPLICATION_RECONCILIATION_REQUIRED'
            and detail(run)['leases'] and len(simset()['commands']) == 1)
        simset(task_status=0, target_id='', current_station='AP0', vx=0, is_stop=True)
        retry = start(p)
        until(retry, lambda r: r['state'] == 'waiting_navigation')
        simset(task_status=4, target_id='AP17', current_station='AP17', vx=0, is_stop=True)
        retried = until(retry, lambda r: r['finished_at'])
        historical = detail(run)
        check('manual rerun reconciles a recovered idle vehicle, preserves failure history and sends only the new request',
            retried['state'] == 'completed' and not retried['leases']
            and historical['state'] == 'failed' and historical['error_code'] == '4222' and not historical['leases']
            and any(e['event_type'] == 'applicationReconciled' and e['detail']['evidence']['previousRunId'] == run for e in retried['events'])
            and simset()['commands'] == [dict(id='AP17'), dict(id='AP17')])
        evidence['result'] = 'PASS'
    finally:
        if app:
            simset(statusSilent=False, silenceAfterApi=0)
            for run in evidence['runs']:
                state = detail(run)
                if not state.get('finished_at'):
                    call('/program/control', dict(runId=run, action='stop'))
                    simset(task_status=4, target_id='AP17', current_station='AP17', vx=0, is_stop=True, error=0)
                    until(run, lambda r: r['finished_at'], 130)
                recover(run)
            if opened:
                call('/connection/close', dict(id=app['id']))
                evidence['connectionClosed'] = True
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
