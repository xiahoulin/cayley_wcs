"""HTTP acceptance on a disposable WCS database. Never point this script at field equipment.

Required env: WCS_TEST_USERNAME, WCS_TEST_PASSWORD. Creates only sim applications;
programs/history intentionally remain in the disposable database for inspection.
"""
import argparse
import json
import os
import subprocess
import time
import urllib.request
import uuid
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--container", help="Optional Docker container for resource evidence")
    parser.add_argument("--hold-seconds", type=int, default=30)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    token = ""
    evidence = {"checks": [], "samples": [], "startedAt": time.time()}
    opened, runs = [], []

    def envelope(path, body=None):
        request = urllib.request.Request(args.base_url.rstrip("/") + path,
            data=json.dumps(body or {}, ensure_ascii=False).encode(),
            headers={"Content-Type": "application/json", **({"Authorization": "Bearer " + token} if token else {})})
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)

    def call(path, body=None):
        result = envelope(path, body)
        assert result.get("isSuccess"), (path, result.get("code"), result.get("errorMessage"))
        return result["data"]

    def check(name, condition):
        assert condition, name
        evidence["checks"].append(name)
        print("PASS", name, flush=True)

    def save(nodes, name):
        return call("/program/save", {"name": name, "definition": {"nodes": nodes}})

    def start(program):
        result = call("/program/start", {"programId": program["id"], "requestId": str(uuid.uuid4())})
        runs.append(result["id"])
        return result["id"]

    def detail(run):
        return call("/program/detail", {"runId": run})

    def until(run, predicate, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            result = detail(run)
            if predicate(result):
                return result
            time.sleep(0.1)
        raise AssertionError((run, "timeout", detail(run)))

    try:
        token = call("/login", {"user_name": os.environ["WCS_TEST_USERNAME"], "password": os.environ["WCS_TEST_PASSWORD"]})["access_token"]
        templates = call("/protocol/templates") + call("/protocol/all")
        source = next(p for p in templates if p["protocol_code"] == "CONVEYOR_SIM")
        app = call("/application/create", {"app_code": "JS_SMOKE_" + uuid.uuid4().hex[:10], "app_name": "JS引擎隔离模拟器",
            "direction": "downstream", "device_type": "conveyor", "enabled": True, "conn_params": {}, "heartbeat_interval_ms": 500})
        protocol = call("/protocol/clone", {"id": source["id"], "app_id": app["id"]})
        protocol = call("/protocol/publish", {"id": protocol["id"], "row_version": protocol["row_version"]})
        app.update(protocol_id=protocol["id"], protocol_revision_id=protocol["published_revision_id"])
        app = call("/application/update", app)
        call("/connection/open", {"id": app["id"]})
        opened.append(app["id"])
        catalog = call("/program/protocols")
        check("published application protocol catalog", any(p["app_id"] == app["id"] and p["available"] for p in catalog))
        program = save([{"id": "move", "type": "PROTOCOL", "appId": app["id"], "revisionId": app["protocol_revision_id"],
            "operation": "execute", "timeoutMs": 15000, "inputs": {"cmd_DestStation": 9}, "outputs": {"status_Position": "task.position"}}], "HTTP协议闭环")
        first, second = start(program), start(program)
        one = until(first, lambda r: r.get("finished_at"))
        two = until(second, lambda r: r.get("finished_at"))
        check("two same-application runs complete with device output", all(r["state"] == "completed" and r["parameters"]["position"] == 9 for r in [one, two]))
        check("protocol return evidence persisted", any(e["event_type"] == "protocolResult" for e in one["events"]))
        check("application leases released after handshake", not one["leases"] and not two["leases"])
        key = "smoke_" + uuid.uuid4().hex[:10]
        call("/program/parameter/save", {"scopeId": "system", "name": key, "type": "number", "value": 1, "version": 0})
        call("/program/parameter/save", {"scopeId": "system", "name": key, "type": "number", "value": 2, "version": 1})
        conflict = envelope("/program/parameter/save", {"scopeId": "system", "name": key, "type": "number", "value": 3, "version": 1})
        check("system parameter CAS conflict", conflict["code"] == 409 and not conflict["isSuccess"])
        waiting = save([{"id": "wait", "type": "WAIT", "durationMs": max(60000, (args.hold_seconds + 30) * 1000)},
            {"id": "done", "type": "SET", "target": "task.done", "value": True}], "10任务压力")
        parallel = [start(waiting) for _ in range(10)]
        for run in parallel:
            until(run, lambda r: r["current_node"] == "wait")
        if args.container:
            processes = subprocess.check_output(["docker", "top", args.container], text=True)
            count = sum("wcs-runtime-" in line and "node" in line for line in processes.splitlines())
            evidence["nodeProcesses"] = count
            check("10 isolated Node processes exist", count == 10)
        rejected = envelope("/program/start", {"programId": waiting["id"], "requestId": str(uuid.uuid4())})
        check("11th run rejected without queue", rejected["code"] == 429 and not rejected["isSuccess"])
        call("/program/control", {"runId": parallel[0], "action": "pause"})
        until(parallel[0], lambda r: r["state"] == "paused")
        check("pause preserves current node", detail(parallel[0])["current_node"] == "wait")
        call("/program/control", {"runId": parallel[0], "action": "resume"})
        deadline = time.monotonic() + args.hold_seconds
        while time.monotonic() < deadline:
            active = call("/program/runs")
            check_name = "10 tasks remain active"
            assert sum(r["id"] in parallel and not r.get("finished_at") for r in active) == 10, check_name
            if args.container:
                output = subprocess.check_output(["docker", "stats", "--no-stream", "--format", "{{json .}}", args.container], text=True)
                evidence["samples"].append(json.loads(output))
            time.sleep(1)
        check("10 tasks remain active during resource sampling", True)
        for run in parallel:
            call("/program/control", {"runId": run, "action": "stop"})
        check("all 10 workers stop and release capacity", all(until(run, lambda r: r.get("finished_at"))["state"] == "cancelled" for run in parallel))
        end = until(start(save([{"id": "alive", "type": "SCRIPT", "script": "task.result = 6 * 7;"}], "容量回收")), lambda r: r.get("finished_at"))
        check("capacity is reusable and JS returns 42", end["state"] == "completed" and end["parameters"]["result"] == 42)
        check("old queue entry retired", envelope("/task/create", {})["code"] == 404)
        evidence["result"] = "PASS"
    finally:
        for run in runs:
            try:
                if not detail(run).get("finished_at"):
                    call("/program/control", {"runId": run, "action": "stop"})
            except Exception:
                pass
        for app in opened:
            try:
                call("/connection/close", {"id": app})
            except Exception:
                pass
        evidence["finishedAt"] = time.time()
        path = Path(args.output)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
