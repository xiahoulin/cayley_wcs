#!/usr/bin/env python3
"""Check and deploy one business login policy. Python 3.10+, Compose v2, Java 25.

Identical standalone copies ship with WMS, WCS and RM. The only policy calculator
is the target service's own JAR. Secrets and the rendered document stay on pipes.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import zipfile

TARGETS = {
    "wms-full": ("wms", "CAYLEY", "backend", "full"),
    "wms-allinone": ("wms", "CAYLEY", "allinone", "allinone"),
    "wcs": ("wcs", "CAYLEYWCS", "backend", "full"),
    "rm": ("rm", "RM", "backend", None),
}
MODES = ("LOCAL", "HYBRID", "SSO_ONLY")
FIELDS = {"auth_mode", "policy_version", "binding_hash", "local_epoch", "sso_epoch"}
MAX = 9007199254740991
ROOT = Path(__file__).resolve().parents[1]


class Refused(Exception):
    """Only fixed, value-free error codes are suitable for operators."""


def require(ok, reason):
    if not ok:
        raise Refused(reason)


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def unique(items):
    result = {}
    for name, value in items:
        require(name not in result, "duplicate_json_field")
        result[name] = value
    return result


def decode(raw):
    return json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique)


def child_env():
    names = {"PATH", "PATHEXT", "HOME", "USERPROFILE", "SYSTEMROOT", "WINDIR", "TEMP", "TMP",
             "TMPDIR", "PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA", "APPDATA", "JAVA_HOME"}
    return {**{k: v for k, v in os.environ.items() if k.upper() in names}, "COMPOSE_DISABLE_ENV_FILE": "true"}


def command(args, stage, data=b"", timeout=60):
    # Never echo Docker, Java or hook errors. They can include the .env or the model.
    try:
        proc = subprocess.run(args, input=data, capture_output=True, cwd=ROOT, env=child_env(), timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        raise Refused(stage+"_unavailable") from None
    require(proc.returncode == 0, stage+"_failed")
    return proc.stdout.strip()


def assignment_file(path):
    require(path.is_file(), "missing_private_env")
    values = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        m = re.fullmatch(r"([a-zA-Z_][a-zA-Z_0-9]*)=(.*)", line)
        require(m, "literal_env_required")
        key, value = m.groups()
        require(key not in values and not key.upper().startswith(("DOCKER_", "COMPOSE_")), "ambiguous_env_key")
        require(value == value.strip() and not re.search(r"""['"$\x00]|\s#""", value), "ambiguous_env_value")
        values[key] = value
    return values


def policy(row):
    require(type(row) is dict and set(row) == FIELDS, "invalid_policy_record")
    version = row["policy_version"]
    require(row["auth_mode"] in MODES and type(version) is int and 1 <= version <= MAX
            and type(row["binding_hash"]) is str and re.fullmatch("[0-9a-f]{64}", row["binding_hash"])
            and all(type(row[k]) is int and 0 <= row[k] <= version for k in ("local_epoch", "sso_epoch")),
            "invalid_policy_record")
    return row


def java_check(args, service, model, previous):
    require(args.jar.is_file(), "missing_candidate_jar")
    app = TARGETS[args.target][0]
    with zipfile.ZipFile(args.jar) as jar:
        require(f"BOOT-INF/classes/com/cayley{app}/auth/LoginReleaseCheck.class" in jar.namelist(),
                "wrong_candidate_jar")
    data = canonical({"service":service, "model":model, "previous":previous})
    result = command(["java", "-jar", str(args.jar.resolve()), "check-login-release"], "candidate_policy", data)
    candidate = policy(decode(result))
    require(candidate["auth_mode"] == args.mode and candidate["policy_version"] == args.version,
            "decision_mismatch")
    return candidate


def material(path):
    # Bind approval to file contents, not only to the name of the key directory.
    require(path.is_absolute() and path.is_dir() and not path.is_symlink(), "key_directory_required")
    result = {}
    for item in sorted(path.iterdir()):
        require(not item.is_symlink() and item.is_file() and item.stat().st_size <= 1048576, "unexpected_key_file")
        result[item.name] = hashlib.sha256(item.read_bytes()).hexdigest()
    require(result, "empty_key_directory")
    return result


def source_values(prefix, raw, effective, prior, args):
    if prior is not None:
        require("AUTH_MODE" in raw, "explicit_mode_required")
        if (prior["auth_mode"] == "SSO_ONLY" and args.mode != "SSO_ONLY"
                or prior["auth_mode"] == "HYBRID" and args.mode == "LOCAL"):
            require(args.restore_local, "explicit_local_return_required")
    require(raw.get("AUTH_MODE", "LOCAL") == args.mode and
            raw.get("AUTH_POLICY_VERSION", "1") == str(args.version), "source_decision_mismatch")
    # The requested policy version is already a validated integer. Exact comparison
    # rejects empty, signed or padded values and prevents a stale reset on a later release.
    reauth = raw.get("AUTH_REAUTH_VERSION", "0")
    require(reauth == "0" or (args.version > 1 and reauth == str(args.version)), "invalid_reauth_version")
    defaults = {"AUTH_MODE":None, "AUTH_POLICY_VERSION":"1" if prefix == "CAYLEY" else None,
                "AUTH_REAUTH_VERSION":"0",
                "KEYCLOAK_ISSUER_URI":"", "KEYCLOAK_CLIENT_ID":"", "KEYCLOAK_REDIRECT_URI":"",
                "KEYCLOAK_TENANT_ID":"1", prefix+"_BROWSER_ORIGIN":"", prefix+"_JWT_MODE":"HS256",
                prefix+"_JWT_KID":"", prefix+"_JWT_HS_ACCEPT_UNTIL":"0"}
    if prefix == "CAYLEYWCS":
        defaults["CAYLEYWCS_AUTH_LEGACY_ACCESS_UNTIL"] = "0"
    for suffix in ("ENABLED", "ISSUER_URI"):
        key = prefix+"_KEYCLOAK_"+suffix
        if prefix != "RM":
            defaults[key] = "" if prefix == "CAYLEY" else None
        else:
            require(key not in raw, "unsupported_legacy_key")
    require(prefix+"_JWT_SECRET" in raw, "explicit_jwt_secret_required")
    defaults[prefix+"_JWT_SECRET"] = None
    for key, fallback in defaults.items():
        require(effective.get(key) == raw.get(key, fallback), "source_render_mismatch")
    # Do not let an alternative Spring property source undo the release decision.
    for key, value in effective.items():
        if key in {"SPRING_APPLICATION_JSON", "SPRING_CONFIG_LOCATION", "SPRING_CONFIG_IMPORT"}:
            require(not value, "unsupported_property_source")
        if key in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "JAVA_OPTS"}:
            require(not re.search(r"(?i)(?:-D|-javaagent:|-agentlib:|@)", value or ""),
                    "jvm_property_override")


def read_keys(prefix, raw, service):
    name = prefix+"_JWT_KEY_DIR"
    host = raw.get(name)
    target = service["environment"].get(name)
    if not host:
        require(not target, "unexpected_key_mount")
        return {}
    source = Path(host)
    mounts = [m for m in service.get("volumes", []) if m["target"] == target]
    require(target and len(mounts) == 1 and mounts[0]["type"] == "bind"
            and mounts[0].get("read_only") is True and source.is_absolute()
            and Path(mounts[0]["source"]).resolve(strict=True) == source.resolve(strict=True),
            "wrong_key_mount")
    return material(source)


def compose_args(args, raw):
    files = [ROOT/"docker-compose.yml"]
    if args.target == "rm":
        if raw.get("RM_BIND_IP"):
            files.append(ROOT/"docker-compose.ip.yml")
        if raw.get("RM_JWT_KEY_DIR"):
            files.append(ROOT/"docker-compose.jwt-keys.yml")
    require(all(f.is_file() for f in files), "missing_compose_source")
    return ["docker", "compose", "-p", args.project, "--project-directory", str(ROOT),
            "--env-file", str(args.env_file.resolve()), *[v for f in files for v in ("-f", str(f))]]


def render(args):
    _, prefix, service, profile = TARGETS[args.target]
    raw = assignment_file(args.env_file)
    cmd = compose_args(args, raw)
    if profile:
        cmd += ["--profile", profile]
    model = decode(command([*cmd, "config", "--format", "json"], "compose_render"))
    spec = model["services"].get(service)
    require(model.get("name") == args.project and spec and (not profile or profile in spec.get("profiles", [])),
            "wrong_deployment_target")
    require(not spec.get("command") and not spec.get("entrypoint") and not spec.get("env_file"),
            "unexpected_backend_override")
    return raw, model


def frozen(args, model, *action, timeout=90):
    # Compose config already doubles dollars in command and healthcheck strings.
    # Do not escape them again. Deployment inputs must be literal assignments.
    _, _, _, profile = TARGETS[args.target]
    cmd = ["docker", "compose", "-p", args.project, "--project-directory", str(ROOT), "-f", "-"]
    if profile:
        cmd += ["--profile", profile]
    source = decode(canonical(model))
    for spec in source["services"].values():
        # The JSON renderer represents ulimits.core=0 as {}, which the Compose
        # input schema rejects. Preserve zero and check round-trip equality.
        if spec.get("ulimits",{}).get("core") == {}:
            spec["ulimits"]["core"] = 0
    return command([*cmd, *action], "compose_"+action[0], canonical(source), timeout)


def inspect(cid):
    require(re.fullmatch("[0-9a-f]{64}", cid), "incorrect_container_id")
    return decode(command(["docker", "container", "inspect", cid], "container_inspect"))[0]


def running(args, service, *, missing=False):
    raw = command(["docker", "ps", "-aq", "--no-trunc",
                   "--filter", "label=com.docker.compose.project="+args.project,
                   "--filter", "label=com.docker.compose.service="+service], "service_inventory")
    if not raw and missing:
        return None
    row = inspect(raw.decode("ascii"))
    labels = row["Config"]["Labels"]
    require(row["State"]["Running"] and labels["com.docker.compose.project"] == args.project
            and labels["com.docker.compose.service"] == service, "service_not_running")
    return row


def read_database(db, combined, sql, stage="read_deployed_policy"):
    # Use the existing database process and its local socket. No fallback to a
    # host address, no second DB process and no migration or policy activation.
    if combined:
        user, options = ["-u","postgres"], '-U postgres -d "$CAYLEY_DB_NAME"'
    else:
        user, options = [], '-U "$POSTGRES_USER" -d "$POSTGRES_DB"'
    return command(["docker", "exec", "-i", *user, "-e", "PGOPTIONS=-c default_transaction_read_only=on",
                    db["Id"], "sh", "-ec", 'exec psql -X -qAt -v ON_ERROR_STOP=1 '+options],
                   stage, sql.encode())


def check_sso_admin(args, model, ids):
    """Refuse live cutover to SSO_ONLY unless at least one valid administrator is bound to SSO."""
    app, _, service, _ = TARGETS[args.target]
    combined = service == "allinone"
    env = model["services"][service]["environment"]
    issuer = env.get("KEYCLOAK_ISSUER_URI") or ""
    tenant = env.get("KEYCLOAK_TENANT_ID") or "1"
    require(bool(re.fullmatch(r"https://[A-Za-z0-9._:/-]{1,512}", issuer)), "invalid_sso_issuer")
    require(bool(re.fullmatch(r"[1-9][0-9]{0,17}", tenant)), "invalid_sso_tenant")
    require(app != "rm" or tenant == "1", "invalid_sso_tenant")
    if app == "wms":
        sql = (
            "SELECT count(*) FROM public.wms_sso_member m "
            'JOIN public."user" u ON u.tenant_id=m.tenant_id AND u.id=m.user_id '
            "JOIN public.human_user_role h ON h.tenant_id=u.tenant_id AND h.user_id=u.id AND h.primary_role "
            "JOIN public.userrole r ON r.tenant_id=h.tenant_id AND r.id=h.role_id "
            "JOIN public.subject_access_policy p ON p.tenant_id=u.tenant_id AND p.user_id=u.id AND p.subject_type='USER' "
            f"WHERE m.tenant_id={tenant} AND m.issuer='{issuer}' AND m.status='BOUND' "
            "AND u.account_kind='HUMAN' AND u.is_valid AND u.retired_at IS NULL "
            "AND r.is_valid AND p.is_tenant_admin;"
        )
    elif app == "wcs":
        sql = (
            "SELECT count(*) FROM public.wcs_sso_member m "
            "JOIN public.wcs_user u ON u.tenant_id=m.tenant_id AND u.id=m.user_id "
            "JOIN public.wcs_userrole r ON r.tenant_id=u.tenant_id AND r.role_name=u.user_role "
            f"WHERE m.tenant_id={tenant} AND m.issuer='{issuer}' AND m.status='BOUND' "
            "AND u.is_valid AND r.is_valid AND u.user_role='admin';"
        )
    else:
        sql = (
            "SELECT count(*) FROM public.rm_sso_member m "
            "JOIN public.rm_user u ON u.tenant_id=m.tenant_id AND u.id=m.user_id "
            "JOIN public.rm_userrole r ON r.tenant_id=u.tenant_id AND r.role_name=u.user_role "
            f"WHERE m.tenant_id=1 AND m.issuer='{issuer}' AND m.status='ACTIVE' "
            "AND u.is_valid AND r.is_valid AND u.user_role='admin';"
        )
    db_row = inspect(ids["allinone" if combined else "postgres"])
    raw_count = read_database(db_row, combined, sql, stage="read_bound_sso_admins")
    require(bool(re.fullmatch(rb"[0-9]+", raw_count)) and int(raw_count) >= 1, "missing_bound_sso_admin")


def ledger(app, db, combined, prepared=False):
    sql = ("SELECT row_to_json(s) FROM (SELECT policy_version,auth_mode,binding_hash,local_epoch,sso_epoch "
           f"FROM public.{app}_login_policy WHERE singleton_id=1) s;")
    row = decode(read_database(db, combined, sql))
    if prepared:
        require(row == {"policy_version":0,"auth_mode":"UNSET","binding_hash":"0"*64,
                        "local_epoch":0,"sso_epoch":0}, "prepared_policy_already_active")
        return None
    return policy(row)


def bind_data(model, db_name, current):
    combined = db_name == "allinone"
    path = "/var/lib/postgresql/17/main" if combined else "/var/lib/postgresql/data"
    data = [m for m in model["services"][db_name]["volumes"] if m["target"] == path]
    require(len(data) == 1, "database_mount_required")
    data = data[0]
    if data["type"] == "volume":
        spec = model["volumes"][data["source"]]
        require(not spec.get("external") and not spec.get("driver_opts"), "external_database_volume")
        name = spec["name"]
        if not current:
            ids = command(["docker","volume","ls","--format","{{.Name}}"], "database_volume_inventory")
            require(name.encode() not in ids.splitlines(), "initial_volume_exists")
    else:
        require(data["type"] == "bind" and combined, "unsupported_database_mount")
        source = Path(data["source"])
        require(source.is_absolute() and source.is_dir() and not source.is_symlink(), "invalid_database_directory")
        if not current:
            require(not any(source.iterdir()), "initial_directory_not_empty")
        name = str(source.resolve())
    if current:
        active = [m for m in current["Mounts"] if m["Destination"] == path]
        require(len(active) == 1 and active[0]["Type"] == data["type"]
                and active[0].get("Name" if data["type"] == "volume" else "Source") == name,
                "database_mount_changed")
    if combined:
        # The all-in-one container owns PostgreSQL itself. Check the data
        # source even if another container mounts it at a different target.
        field = "Name" if data["type"] == "volume" else "Source"
        template = ("{{range .Mounts}}{{if eq .Type "+json.dumps(data["type"])+
                    "}}{{if eq ."+field+" "+json.dumps(name)+"}}{{$.Id}}{{println}}{{end}}{{end}}{{end}}")
        owners = set()
        cids = command(["docker","ps","-q","--no-trunc"], "active_container_ids").decode().split()
        for start in range(0, len(cids), 64):
            group = cids[start:start+64]
            require(all(re.fullmatch("[0-9a-f]{64}", cid) for cid in group), "invalid_container_id")
            matches = command(["docker","container","inspect","--format",template,*group],
                              "database_owners").decode().split()
            owners.update(matches)
        require(owners == ({current["Id"]} if current else set()), "database_not_exclusive")


def fixed_names(model, rows):
    for service, row in rows.items():
        name = model["services"][service].get("container_name")
        if name:
            require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]+", name), "invalid_container_name")
            found = command(["docker","ps","-aq","--no-trunc","--filter","name=^/"+re.escape(name)+"$"],
                            "fixed_container_name")
            require(found == (row["Id"].encode() if row else b""), "container_name_conflict")


def snapshot(args, model, *, after=False):
    app, prefix, service, _ = TARGETS[args.target]
    combined = service == "allinone"
    db_name = service if combined else "postgres"
    services = [service] if combined else [service,"postgres","redis","frontend"]
    preparing = args.prepared_wms and not after
    if preparing:
        services.append("bot-service")
    rows = {key:running(args, key, missing=args.initial or preparing) for key in services}
    fixed_names(model, rows)
    if args.initial:
        require(not any(rows.values()), "initial_target_exists")
        bind_data(model, db_name, None)
        return None, {}
    if preparing:
        require({k for k,v in rows.items() if v} == {"postgres","redis"}, "prepared_services_mismatch")
        bind_data(model, db_name, rows["postgres"])
        return ledger(app,rows["postgres"],False,True), {k:v["Id"] for k,v in rows.items() if v}
    bind_data(model, db_name, rows[db_name])
    active = dict(kv.split("=",1) for kv in rows[service]["Config"]["Env"] if "=" in kv)
    env = model["services"][service]["environment"]
    for k in (prefix+"_DB_USER", prefix+"_DB_NAME", prefix+"_DB_PASSWORD", prefix+"_DATASOURCE_URL",
              prefix+"_DB_URL", prefix+"_REDIS_HOST", prefix+"_REDIS_PORT"):
        require(active.get(k) == env.get(k), "connection_change_requires_separate_migration")
    require(active.get(prefix+"_JWT_SECRET") == env.get(prefix+"_JWT_SECRET") or args.rotate_secret,
            "secret_change_requires_rotation")
    prior = ledger(app, rows[db_name], combined)
    require(active.get("AUTH_MODE","LOCAL") == prior["auth_mode"] and
            active.get("AUTH_POLICY_VERSION","1") == str(prior["policy_version"]), "active_policy_mismatch")
    return prior, {name:row["Id"] for name,row in rows.items()}


def ingress_identity(args):
    if args.ingress_hook:
        path = args.ingress_hook
        require(path.is_absolute() and path.is_file() and not path.is_symlink(), "invalid_ingress_hook")
        return {"hook":str(path), "digest":hashlib.sha256(path.read_bytes()).hexdigest()}
    return {"standalone":args.standalone}


def pin_running_images(service, ids, model):
    """Pin the images on the selected containers, never a possibly retagged name."""
    for name in ([service] if service=="allinone" else [service,"frontend"]):
        row = inspect(ids[name])
        image = row.get("Image")
        require(row["Id"]==ids[name] and row["State"]["Running"] and
                isinstance(image,str) and re.fullmatch("sha256:[0-9a-f]{64}",image),
                "running_image_unavailable")
        found = command(["docker","image","inspect","--format","{{.Id}}",image],"running_image_lookup")
        require(found == image.encode(), "running_image_changed")
        model["services"][name]["image"] = image


def plan(args):
    _, prefix, service, _ = TARGETS[args.target]
    raw, model = render(args)
    if args.action == "check":
        require(not args.prepared_wms, "offline_history_required")
        require(bool(args.previous) != args.initial, "offline_history_required")
        previous = policy(decode(args.previous.read_bytes())) if args.previous else None
        ids = {}
    else:
        require(not args.previous, "live_history_only")
        require(not any(os.environ.get(k) for k in ("DOCKER_HOST","DOCKER_CONTEXT","DOCKER_CONFIG")),
                "use_default_local_engine")
        endpoint = command(["docker","context","inspect","--format","{{.Endpoints.docker.Host}}"], "engine")
        require(endpoint.startswith((b"unix:///", b"npipe:////./pipe/")), "local_engine_required")
        require(not args.initial or args.target != "wms-full", "prepare_wms_database_first")
        require(args.initial or args.prepared_wms or args.standalone or args.ingress_hook, "specify_ingress")
        require(args.initial or service != "allinone" or args.accept_session_loss, "allinone_session_loss")
        previous, ids = snapshot(args, model)
    spec = model["services"][service]
    if args.target == "wms-full" and args.action != "check":
        require(spec["environment"].get("SPRING_FLYWAY_ENABLED") == "false",
                "wms_requires_independent_migration")
    source_values(prefix, raw, spec["environment"], previous, args)
    keys = read_keys(prefix, raw, spec)
    if args.reuse_running_images:
        pin_running_images(service, ids, model)
    candidate = java_check(args, service, model, previous)
    if args.action != "check" and not args.initial and not args.prepared_wms and args.mode == "SSO_ONLY":
        check_sso_admin(args, model, ids)
    with args.jar.open("rb") as stream:
        digest = hashlib.sha256()
        for block in iter(lambda: stream.read(1024*1024), b""):
            digest.update(block)
    # A private approval binds the target, old containers, rendered service graph,
    # key bytes and candidate to a particular run. Do not publish the approval.
    approved = [args.target, args.project, digest.hexdigest(), model, keys, previous,
                ids, candidate, ingress_identity(args)]
    if args.reuse_running_images:
        approved.append("reuse-running-images")
    proposal = hashlib.sha256(canonical(approved)).hexdigest()
    return model, previous, ids, candidate, proposal


def hook(args, action, cid):
    if args.ingress_hook:
        request = {"action":action, "project":args.project, "target":args.target, "container":cid}
        result = decode(command([str(args.ingress_hook)], "ingress_"+action, canonical(request), 120))
        require(result == {**request, "ok":True} and result.get("ok") is True,
                "ingress_acknowledgement_required")


def check_image(args, model, previous, candidate):
    _, prefix, name, _ = TARGETS[args.target]
    spec = model["services"][name]
    image = spec.get("image") or args.project+"-"+name
    digest = command(["docker","image","inspect","--format","{{.Id}}",image], "image_identity").decode()
    require(re.fullmatch("sha256:[0-9a-f]{64}", digest), "invalid_image_identity")
    # No application volume, DB credentials in argv, network, or regular entrypoint.
    # Only the signed-material directory (if configured) is mounted read-only.
    inside = decode(canonical(model))
    target = spec["environment"].get(prefix+"_JWT_KEY_DIR")
    mounts = []
    if target:
        entry = next(v for v in inside["services"][name]["volumes"] if v["target"] == target)
        require("," not in entry["source"] and "," not in target, "ambiguous_signing_mount")
        mounts = ["--mount", "type=bind,readonly,src="+entry["source"]+",dst="+target]
        entry["source"] = target
    data = canonical({"model":inside, "service":name, "previous":previous})
    answer = command(["docker","run","--rm","-i","--network","none","--pull","never","--read-only",
                      "--tmpfs","/tmp:rw,nosuid,nodev,size=32m","--cap-drop","ALL",*mounts,
                      "--entrypoint","java",digest,"-jar","/app/app.jar","check-login-release"],
                     "isolated_image_policy", data, 120)
    require(policy(decode(answer)) == candidate, "image_policy_mismatch")
    return digest


def check_wms_image(args, model, ids, image):
    # An activated tenant accepts exactly the release built into the image.
    # Changing that release requires the separate, audited WMS upgrade process.
    metadata = decode(command(["docker","run","--rm","--network","none","--pull","never",
                    "--read-only","--tmpfs","/tmp:rw,nosuid,nodev,size=32m","--cap-drop","ALL",
                    "--entrypoint","java",image,"-jar","/app/app.jar","check-release-identity"],
                    "wms_image_identity", timeout=120))
    require(set(metadata) == {"release_hash","manifest_hash"} and
            all(type(v) is str and re.fullmatch("[0-9a-f]{64}",v) for v in metadata.values()),
            "invalid_wms_release_identity")
    if args.initial:
        return
    combined = args.target == "wms-allinone"
    db = inspect(ids["allinone" if combined else "postgres"])
    mismatch = read_database(db, combined, f"""
        SELECT count(*) FROM public.tenant_registry r
        JOIN public.tenant_cutover_control c ON c.tenant_id=r.tenant_id
        WHERE r.status='ACTIVE' AND c.phase='ENFORCED' AND c.confirmed_at IS NOT NULL
        AND (c.release_hash IS DISTINCT FROM '{metadata["release_hash"]}'
             OR c.manifest_hash IS DISTINCT FROM '{metadata["manifest_hash"]}');
    """)
    require(mismatch == b"0", "wms_active_tenant_upgrade_required")
    if combined:
        return
    # For full, verify the candidate against the existing DB using the runtime
    # role, with no migration credentials, host-published port or storage mount.
    network = model["networks"]["default"]["name"]
    require(network in db["NetworkSettings"]["Networks"] and not model["networks"]["default"].get("external"),
            "unexpected_wms_network")
    env = model["services"]["backend"]["environment"]
    url = env["CAYLEY_DATASOURCE_URL"]
    require(re.fullmatch(r"jdbc:postgresql://postgres:5432/[A-Za-z0-9_-]+",url), "unexpected_wms_database")
    params = [url,env["CAYLEY_DB_USER"],env["CAYLEY_DB_PASSWORD"]]
    require(all(v and not re.search(r"[\r\n]",v) for v in params), "invalid_wms_runtime_settings")
    command(["docker","run","--rm","-i","--network",network,"--pull","never","--read-only",
             "--tmpfs","/tmp:rw,nosuid,nodev,size=32m","--cap-drop","ALL","--entrypoint","sh",image,"-ec",
             'IFS= read -r CAYLEY_DATASOURCE_URL; IFS= read -r CAYLEY_DB_USER; IFS= read -r CAYLEY_DB_PASSWORD; '
             'export CAYLEY_DATASOURCE_URL CAYLEY_DB_USER CAYLEY_DB_PASSWORD; '
             'exec java -Dloader.main=com.cayleywms.migration.MigrationMain -cp /app/app.jar '
             'org.springframework.boot.loader.launch.PropertiesLauncher --verify-runtime'],
            "wms_runtime_boundary", ("\n".join(params)+"\n").encode(), 120)


def wait_ready(args, model, old, candidate, image):
    app, _, name, _ = TARGETS[args.target]
    row = running(args, name)
    require(row["Image"] == image and row["Id"] != old.get(name), "unexpected_backend_identity")
    if name == "allinone":
        # The original allinone image has no Compose healthcheck.
        ready = False
        for _ in range(80):
            try:
                command(["docker","exec",row["Id"],"bash","-ec",
                         'exec 3<>/dev/tcp/127.0.0.1/"$CAYLEY_BACKEND_PORT"; '
                         r'''printf 'GET /health/ready HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3; '''
                         'IFS= read -r line <&3; [[ "$line" == *" 200 "* ]]'], "combined_health", timeout=8)
                ready = True
                break
            except Refused:
                time.sleep(2)
        require(ready, "allinone_not_ready")
    else:
        require(row["State"].get("Health",{}).get("Status") == "healthy", "backend_not_healthy")
    actual, current = snapshot(args, model, after=True) if not args.initial else (ledger(
        app, row if name == "allinone" else running(args,"postgres"), name == "allinone"), {})
    require(actual == candidate, "applied_policy_mismatch")
    for dep in ("postgres", "redis"):
        if dep in old:
            require(current[dep] == old[dep], "storage_identity_changed")
    if "frontend" in old:
        require(current["frontend"] != old["frontend"], "frontend_not_replaced")
        if args.reuse_running_images:
            require(inspect(current["frontend"])["Image"]==model["services"]["frontend"]["image"],
                    "unexpected_frontend_image")
    return row["Id"]


def apply(args, prepared):
    model, previous, ids, candidate, proposal = prepared
    require(secrets.compare_digest(proposal, args.approval or ""), "approval_mismatch")
    _, _, name, _ = TARGETS[args.target]
    targets = [name] if name == "allinone" else [name, "frontend"]
    if args.prepared_wms:
        targets.append("bot-service")
    # Build and validate before contacting a load balancer or stopping a process.
    if not args.reuse_running_images:
        frozen(args, model, "build", *targets, timeout=2400)
    image = check_image(args, model, previous, candidate)
    if args.reuse_running_images:
        require(image==model["services"][name]["image"], "running_image_changed")
    if args.target.startswith("wms-"):
        check_wms_image(args, model, ids, image)
    require(plan(args)[-1] == proposal, "inputs_changed_during_build")
    deploy = decode(canonical(model))
    deploy["services"][name]["image"] = image
    effective = decode(frozen(args, deploy, "config", "--format", "json"))
    require(effective == deploy, "frozen_model_changed")
    if not args.initial and not args.prepared_wms:
        hook(args, "drain", ids[name])
        # Re-read after the external drain; concurrent changes never justify
        # stopping a newly elected or unrelated instance.
        require(plan(args)[-1] == proposal, "inputs_changed_while_draining")
        if name != "allinone":
            command(["docker","stop","--time","45",ids["frontend"]], "stop_frontend", timeout=60)
        command(["docker","stop","--time","90",ids[name]], "stop_backend", timeout=110)
        require(not inspect(ids[name])["State"]["Running"], "old_process_still_running")
    command_args = ["up","-d","--no-build","--pull","never","--wait","--wait-timeout","210"]
    if args.prepared_wms:
        command_args += ["--no-deps"]
    elif not args.initial:
        command_args += ["--no-deps","--force-recreate"]
    frozen(args, deploy, *command_args, *targets, timeout=270)
    active = wait_ready(args, deploy, ids, candidate, image)
    # Never automatically restore a predecessor after a migration or a policy change.
    hook(args, "restore", active)


@contextmanager
def deployment_lock(args):
    # Cross-process lock for this local checkout. Never remove a pre-existing lock.
    path = ROOT/(".login-release-"+args.project+".lock")
    try:
        with path.open("x", encoding="ascii") as stream:
            stream.write(str(os.getpid()))
    except FileExistsError:
        raise Refused("deployment_in_progress") from None
    try:
        yield
    finally:
        path.unlink()


def arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("action", choices=("check","plan","apply"))
    parser.add_argument("--target", choices=TARGETS, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--env-file", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--mode", choices=MODES, required=True)
    parser.add_argument("--version", type=int, required=True)
    parser.add_argument("--previous", type=Path, help="Only for offline check. Never used for plan or apply.")
    parser.add_argument("--initial", action="store_true", help="First installation on empty storage only.")
    parser.add_argument("--prepared-wms", action="store_true",
                        help="WMS full first boot with PostgreSQL and Redis already prepared.")
    parser.add_argument("--rotate-secret", action="store_true")
    parser.add_argument("--restore-local", action="store_true")
    parser.add_argument("--accept-session-loss", action="store_true")
    parser.add_argument("--reuse-running-images", action="store_true",
                        help="Recreate an existing deployment from its exact current application images without building.")
    ingress = parser.add_mutually_exclusive_group()
    ingress.add_argument("--standalone", action="store_true", help="No upstream. Stop the local frontend first.")
    ingress.add_argument("--ingress-hook", type=Path, help="Absolute path of trusted drain/restore executable.")
    parser.add_argument("--approval", help="Exact SHA256 from plan, required only for apply.")
    args = parser.parse_args(argv)
    require(re.fullmatch("[a-z0-9][a-z0-9_-]{0,62}", args.project), "invalid_project")
    require(0 < args.version <= MAX, "invalid_version")
    require(not args.reuse_running_images or
            (args.action != "check" and not args.initial and not args.prepared_wms),
            "reuse_requires_running_deployment")
    require(not args.prepared_wms or (args.target == "wms-full" and not args.initial),
            "invalid_prepared_target")
    require((args.action == "apply") == (args.approval is not None), "approval_required_only_for_apply")
    return args


def run(args):
    prepared = plan(args)
    _, previous, _, candidate, proposal = prepared
    if args.action == "apply":
        apply(args, prepared)
    result = {"result":args.action, "target":args.target, "project":args.project, "previous":previous,
              "candidate":candidate}
    if args.reuse_running_images:
        name = TARGETS[args.target][2]
        services = [name] if name=="allinone" else [name,"frontend"]
        result["images"] = {key:prepared[0]["services"][key]["image"] for key in services}
    if args.action == "plan":
        result["approval"] = proposal
    print(canonical(result).decode())


def main(argv=None):
    try:
        args = arguments(argv)
        if args.action == "apply":
            with deployment_lock(args):
                run(args)
        else:
            run(args)
        return 0
    except Exception as error:
        print(json.dumps({"refused":str(error) if isinstance(error, Refused) else "invalid_input_or_response"}),
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
