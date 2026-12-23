#!/usr/bin/env python3
"""TEST ONLY: disaster recovery drill. A two-node site is lost whole and rebuilt from off-site material only.

Site: two jllm-web nodes on Redis, PostgreSQL, MinIO and a Docker host (the services of cluster_nodes.py, the same
compose file and ports, so do not run both at once). The model is the offline `fake` provider.

1. Build the site and give it checkable data: a role with a docker sandbox, a user with a password, a chat with a
   message, a file in the chat's sandbox workspace.
2. Take the off-site material into a folder of its own: the jllm backup archive (chats, files and secrets, under a
   passphrase), a PostgreSQL dump, and the keys (JLLM_TOKEN_KEY, JLLM_SNAPSHOT_KEY, the passphrase).
3. Destroy the site: nodes killed, services removed with their data, the sandbox containers and volumes removed.
4. Path A (database dump): new services, the dump loaded, new nodes. Sign-in, role and chat checked.
5. Destroy again. Path B (archive): new services and nodes on an empty store, the archive validated and restored
   through the admin API. Sign-in, role, chat and the sandbox workspace file checked; a second dry run changes nothing.
Each path reports its recovery time (from the empty machine to the checks passed). Docs:
docs/enterprise/disaster-recovery.md.

  py test/stack/dr_drill.py [--build] [--keep] [--docker-host URL] [--report FILE]

Needs what cluster_nodes.py needs. Standard library only. Exit code 1 when a check fails.
"""
import argparse
import base64
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request

import cluster_nodes as cn
from cluster_nodes import check, wait_for, Client, Node, Services, run_on

ROLE, USER, PW = "dr-role", "dr-user", "Dr-drill-pw-12345!"
PASSPHRASE = "dr-drill-" + secrets.token_hex(8)
NODES = {"node-a": 18181, "node-b": 18182}


class Site:
    """One incarnation of the site: services and nodes on a fresh work folder, the keys from off-site."""

    def __init__(self, label, work, java, staged, env_base, keys):
        self.label = label
        self.dir = os.path.join(work, label)
        self.svc = Services(self.dir, env_base)
        self.svc.pg_password, self.svc.s3_secret = keys["pgPassword"], keys["s3Secret"]
        self.svc.env.update({"CLUSTER_PG_PASSWORD": keys["pgPassword"], "CLUSTER_S3_SECRET": keys["s3Secret"]})
        self.env = dict(self.svc.env)
        self.env["JLLM_TOKEN_KEY"] = keys["tokenKey"]
        self.env["JLLM_SNAPSHOT_KEY"] = keys["snapshotKey"]
        self.java, self.staged = java, staged
        self.nodes = {}

    def services(self):
        self.svc.up()

    def start_nodes(self):
        for name, port in NODES.items():
            n = Node(name, port, self.dir, self.java, self.staged, self.svc, self.env)
            self.nodes[name] = n
            n.start()
            n.live()      # one after the other: the first creates the schema

    def destroy(self):
        """The whole site is gone: nodes, services and their data, the sandbox containers and volumes."""
        for n in self.nodes.values():
            n.kill()
            n.stop()
        self.svc.down()
        remove_sandboxes(self.svc)


def remove_sandboxes(svc):
    ids = svc.docker("ps", "-aq", "--filter", f"label=jllm.user={USER}").stdout.split()
    volumes = []
    for cid in ids:
        out = svc.docker("inspect", "--format", "{{range .Mounts}}{{if .Name}}{{.Name}} {{end}}{{end}}", cid).stdout
        volumes += out.split()
        svc.docker("rm", "-f", "-v", cid)
    for v in volumes:
        svc.docker("volume", "rm", "-f", v)


def admin_setup(admin, a, svc):
    check("admin signs in", admin.login(a, "admin", "admin") == 200)
    s, r = admin.call(a, "PUT", f"/api/admin/providers/{cn.PROVIDER}", {"type": "fake", "model": "echo"})
    check("fake provider stored", s == 200, (s, r))
    s, r = admin.call(a, "PUT", "/api/admin/providers/_default", {"name": cn.PROVIDER})
    check("fake provider is the default", s == 200, (s, r))
    s, r = admin.call(a, "PUT", "/api/admin/sandbox/snapshots", {"settings": {
        "backend": "s3", "perStep": True,
        "s3": {"endpoint": f"http://127.0.0.1:{cn.S3_PORT}", "region": "us-east-1", "bucket": cn.BUCKET, "prefix": "jllm/",
               "accessKey": svc.s3_access, "secretKey": "env:CLUSTER_S3_SECRET", "pathStyle": True}}})
    check("snapshot store on MinIO in force", s == 200 and isinstance(r, dict) and r.get("ok"), (s, r))


def seed(admin, user, a, b, marker):
    s, r = admin.call(a, "POST", "/api/admin/roles", {"name": ROLE, "tools": ["bash"], "approval": "off",
                                                      "sandbox": {"kind": "docker-open", "scope": "chat"}})
    check("role with a docker sandbox created", s in (200, 201), (s, r))
    s, r = admin.call(a, "POST", "/api/admin/users", {"id": USER, "name": USER, "role": ROLE, "password": PW})
    check("user created", s in (200, 201), (s, r))
    check("the user signs in", user.login(b, USER, PW) == 200)
    chat = user.new_chat(a)
    canned = ["ok", {"toolUses": [{"name": "bash", "input": {"command": f"echo {marker} > dr.txt && cat dr.txt"}}]}, "written"]
    w = run_on(user, a, a, chat, "!cannedlist " + json.dumps(canned), 60)
    check("canned tool calls loaded", w.finished(), (w.types(), w.error))
    w = run_on(user, a, b, chat, "write the marker", 180)
    check("the marker file is written in the chat's sandbox", w.finished() and marker in " ".join(w.tool_results()),
          (w.types(), w.error))
    w = run_on(user, b, a, chat, f"remember {marker}", 60)
    check("a chat message holds the marker", w.finished() and marker in w.text_out(), (w.types(), w.error))
    snaps = wait_for(lambda: admin.call(b, "GET", f"/api/admin/sandbox/snapshots/chats/{chat}")[1], 30)
    check("the workspace snapshot is stored", isinstance(snaps, list) and len(snaps) > 0, snaps)
    return chat


def take_offsite(admin, a, svc, offsite):
    os.makedirs(offsite)
    req = urllib.request.Request(a.base + "/api/admin/backup", method="POST", headers={"Content-Type": "application/json"},
                                 data=json.dumps({"includeChats": True, "includeFiles": True, "includeSecrets": True,
                                                  "passphrase": PASSPHRASE}).encode())
    archive = os.path.join(offsite, "jllm-backup.zip")
    with admin.opener.open(req, timeout=300) as r, open(archive, "wb") as f:
        shutil.copyfileobj(r, f)
    check("backup archive taken (chats, files, secrets)", os.path.getsize(archive) > 0)
    dump = os.path.join(offsite, "jllm.pgdump")
    with open(dump, "wb") as f:
        r = subprocess.run(["docker", "exec", svc.container("postgres"), "pg_dump", "-U", "jllm", "-d", "jllm", "-Fc"],
                           env=svc.env, stdout=f, stderr=subprocess.PIPE)
    check("PostgreSQL dump taken", r.returncode == 0 and os.path.getsize(dump) > 0, r.stderr)
    return archive, dump


def verify(admin, user, node, chat, marker, label):
    check(f"{label}: admin signs in with the old password", admin.login(node, "admin", "admin") == 200)
    check(f"{label}: the user signs in with the old password", user.login(node, USER, PW) == 200)
    s, roles = admin.call(node, "GET", "/api/admin/roles")
    check(f"{label}: the role is back", s == 200 and ROLE in json.dumps(roles), s)
    s, body = user.call(node, "GET", f"/api/chat/{chat}")
    check(f"{label}: the chat is back with its message", s == 200 and marker in json.dumps(body), s)


def restore_archive(admin, a, archive):
    with open(archive, "rb") as f:
        data = f.read()
    req = urllib.request.Request(a.base + "/api/admin/restore/validate?mode=replace", method="POST", data=data,
                                 headers={"Content-Type": "application/zip", "X-Backup-Passphrase": PASSPHRASE})
    with admin.opener.open(req, timeout=300) as r:
        validated = json.loads(r.read())
    report = validated.get("report", {})
    check("path B: the dry run accepts the archive", report.get("ok") is True, report)
    s, started = admin.call(a, "POST", "/api/admin/restore", {"source": validated.get("source"), "mode": "replace",
                                                               "leaveMaintenance": True, "passphrase": PASSPHRASE,
                                                               "confirm": "RESTORE"})
    check("path B: the restore starts", s == 202, (s, started))
    task = None

    def done():
        nonlocal task
        task = admin.call(a, "GET", f"/api/admin/restore/{started['id']}")[1]
        return isinstance(task, dict) and task.get("state") != "RUNNING"
    wait_for(done, 600, 1)
    check("path B: the restore is DONE", isinstance(task, dict) and task.get("state") == "DONE", task)
    return validated.get("source")


def dry_run_again(admin, a, archive):
    admin.login(a, "admin", "admin")   # the restored administrator
    with open(archive, "rb") as f:
        data = f.read()
    req = urllib.request.Request(a.base + "/api/admin/restore/validate?mode=replace", method="POST", data=data,
                                 headers={"Content-Type": "application/zip", "X-Backup-Passphrase": PASSPHRASE})
    with admin.opener.open(req, timeout=300) as r:
        report = json.loads(r.read()).get("report", {})
    changes = [s for s in report.get("sections", []) if s.get("added") or s.get("replaced") or s.get("removed")]
    check("path B: a second dry run of the archive changes nothing", report.get("ok") and not changes, changes or report)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--build", action="store_true")
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--docker-host")
    ap.add_argument("--report")
    o = ap.parse_args()
    java = cn.java_bin()
    if cn.java_major(java) < 21:
        sys.exit(f"{java} is not a JDK 21 or later: set JLLM_JAVA or JAVA_HOME")
    if o.build:
        cn.build()
    work = tempfile.mkdtemp(prefix="jllm-dr-")
    print(f"work folder {work}", flush=True)
    env_base = cn.docker_env(o.docker_host)
    keys = {"tokenKey": base64.b64encode(secrets.token_bytes(32)).decode(),
            "snapshotKey": base64.b64encode(secrets.token_bytes(32)).decode(),
            "pgPassword": secrets.token_hex(12), "s3Secret": secrets.token_hex(16), "passphrase": PASSPHRASE}
    marker = "dr-marker-" + secrets.token_hex(6)
    staged, site = None, None
    try:
        staged = cn.stage(work, cn.revision())

        # 1. the site, with data
        site = Site("site-1", work, java, staged, env_base, keys)
        site.services()
        site.start_nodes()
        a, b = site.nodes["node-a"], site.nodes["node-b"]
        admin, user = Client(), Client()
        admin_setup(admin, a, site.svc)
        chat = seed(admin, user, a, b, marker)

        # 2. off-site material
        offsite = os.path.join(work, "offsite")
        archive, dump = take_offsite(admin, a, site.svc, offsite)
        with open(os.path.join(offsite, "keys.json"), "w", encoding="utf-8") as f:
            json.dump(keys, f)
        lost_at = time.time()

        # 3. disaster
        site.destroy()
        check("site destroyed: no sandbox container of the user left",
              site.svc.docker("ps", "-aq", "--filter", f"label=jllm.user={USER}").stdout.strip() == "")

        # 4. path A: the database dump
        t0 = time.time()
        site = Site("site-a", work, java, staged, env_base, keys)
        site.services()
        with open(dump, "rb") as f:
            r = subprocess.run(["docker", "exec", "-i", site.svc.container("postgres"), "pg_restore", "-U", "jllm",
                                "-d", "jllm", "--no-owner", "--exit-on-error"], env=site.svc.env, stdin=f,
                               capture_output=True)
        check("path A: the dump loads into the new PostgreSQL", r.returncode == 0, r.stderr.decode("utf-8", "replace"))
        site.start_nodes()
        admin, user = Client(), Client()
        verify(admin, user, site.nodes["node-b"], chat, marker, "path A")
        cn.metrics["pathARecoverySeconds"] = round(time.time() - t0, 1)
        site.destroy()

        # 5. path B: empty store and the archive
        t0 = time.time()
        site = Site("site-b", work, java, staged, env_base, keys)
        site.services()
        site.start_nodes()
        a, b = site.nodes["node-a"], site.nodes["node-b"]
        admin, user = Client(), Client()
        admin_setup(admin, a, site.svc)
        restore_archive(admin, a, archive)
        dry_run_again(admin, a, archive)   # before anything new is written
        verify(admin, user, b, chat, marker, "path B")
        canned = ["ok", {"toolUses": [{"name": "bash", "input": {"command": "cat dr.txt"}}]}, "read"]
        w = run_on(user, b, b, chat, "!cannedlist " + json.dumps(canned), 60)
        check("path B: canned tool calls loaded", w.finished(), (w.types(), w.error))
        w = run_on(user, b, a, chat, "read the marker", 180)
        res = " ".join(w.tool_results())
        check("path B: the sandbox workspace file is back (new container from the restored snapshot)",
              w.finished() and marker in res, (w.types(), res, w.error))
        cn.metrics["pathBRecoverySeconds"] = round(time.time() - t0, 1)
        cn.metrics["recoveryPointAgeSecondsAtLoss"] = round(lost_at - os.path.getmtime(archive), 1)
        cn.metrics["archiveBytes"] = os.path.getsize(archive)
    except Exception as e:  # report what was reached, then clean up
        check("drill ran to the end", False, repr(e))
    finally:
        if o.report:
            cn.write_report(o.report, "dr_drill.py", staged and staged["jar"], env_base)
        if o.keep:
            print(f"kept: services (compose project {cn.PROJECT}), {work}")
        elif site:
            site.destroy()
            if not cn.failed():
                shutil.rmtree(work, ignore_errors=True)
            else:
                print(f"node logs kept in {work}")
    print(f"\n{len(cn.results) - len(cn.failed())} passed, {len(cn.failed())} failed")
    return 1 if cn.failed() else 0


if __name__ == "__main__":
    sys.exit(main())
