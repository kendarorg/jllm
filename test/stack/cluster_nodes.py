#!/usr/bin/env python3
"""TEST ONLY: three jllm-web nodes on one Redis, one PostgreSQL, one MinIO and one Docker host; nodes killed, services
and a node's Redis link cut on purpose.

The shared services come from test/compose/compose.cluster.yaml (project jllm-cluster-test, loopback ports). The
nodes are host processes of the built jllm-web jar (node-a, node-b, node-c), so the sandboxes run on the Docker host of
the docker CLI of this script (the local one unless --docker-host). PostgreSQL and MinIO are reached through a TCP gate
of this script, and node-c reaches Redis through one of its own, so an outage is a cut of the gate (the services keep
their data, which lives in tmpfs). The model is the offline `fake` provider: the checks verify the cluster, not a
model. Docs: docs/enterprise/open-test-recipes.md (Multi-node test).

  py test/stack/cluster_nodes.py [--build] [--keep] [--quick] [--docker-host URL] [--report FILE]

--build        package jllm-web and the SQL and cluster starters first (mvn, JDK 21)
--keep         leave the services, the nodes and the work folder (default: everything removed)
--quick        skip the sweep-leader change (it waits for a leader lease to expire, up to 3 minutes)
--docker-host  the Docker host of the services and the sandboxes (default: DOCKER_HOST is dropped: the local daemon)
--report       write the result (commit, jar SHA-256, every check with its time, measured times) as JSON to FILE

Needs Python 3.9+, docker with compose, a JDK 21 (JLLM_JAVA, else JAVA_HOME, else java on the PATH) and the PostgreSQL
driver in .downloaded-libs/postgres (dist/template/fetch-sql-driver.sh postgres; .ps1 on Windows). Standard library only. Exit code 1 when a
check fails.
"""
import argparse
import base64
import datetime
import glob
import hashlib
import hmac
import http.cookiejar
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
COMPOSE = os.path.join(ROOT, "test", "compose", "compose.cluster.yaml")
PROJECT = "jllm-cluster-test"
REDIS_PORT, PG_PORT, S3_PORT = 16379, 15432, 19000
PG_GATE, S3_GATE, REDIS_C_GATE = 15433, 19001, 16380   # the gates in front of PostgreSQL, MinIO, and node-c's Redis
NODES = {"node-a": 18181, "node-b": 18182, "node-c": 18183}
BUCKET = "jllm-snapshots"
PREFIX = "jllm:"                     # jllm.cluster.redis.prefix
PROVIDER = "fake-cluster"
ROLE, USER, PW = "cluster-test", "cluster-user", "Cluster-pw-12345!"
LATENCY_MS = 250                     # per streamed word of the fake model: a long answer runs long enough to kill its node

results = []
metrics = {}
STARTED = time.time()


def check(name, ok, detail=""):
    results.append({"name": name, "ok": bool(ok), "seconds": round(time.time() - STARTED, 1),
                    "detail": "" if ok else str(detail)[:400]})
    print(("PASS " if ok else "FAIL ") + name + ((" :: " + str(detail)[:400]) if detail and not ok else ""), flush=True)
    return bool(ok)


def failed():
    return [r["name"] for r in results if not r["ok"]]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def write_report(path, script, jar, env):
    """The evidence of a run: what was tested (commit, jar), where, and every check with its time."""
    def out(*args):
        r = subprocess.run(args, cwd=ROOT, env=env, capture_output=True, text=True)
        return r.stdout.strip() if r.returncode == 0 else ""
    report = {
        "script": script,
        "started": datetime.datetime.fromtimestamp(STARTED, datetime.timezone.utc).isoformat(timespec="seconds"),
        "finished": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
        "revision": revision(), "commit": out("git", "rev-parse", "HEAD"),
        "dirty": bool(out("git", "status", "--porcelain", "--untracked-files=no")),
        "jar": os.path.basename(jar) if jar else "", "jarSha256": sha256_file(jar) if jar and os.path.exists(jar) else "",
        "dockerServer": out("docker", "version", "--format", "{{.Server.Version}}"),
        "passed": len(results) - len(failed()), "failed": len(failed()), "ok": not failed() and bool(results),
        "metrics": metrics, "checks": results}
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(report, f, indent=2)
    print(f"report written to {path}", flush=True)


class Gate(threading.Thread):
    """A TCP forwarder on loopback; cut() drops every connection and refuses new ones until open()."""

    def __init__(self, listen, target):
        super().__init__(daemon=True)
        import socket
        self.socket = socket
        self.target = target
        self.server = socket.create_server(("127.0.0.1", listen))
        self.lock = threading.Lock()
        self.conns = []
        self.closed = False

    def run(self):
        while True:
            try:
                client, _ = self.server.accept()
            except OSError:
                return
            with self.lock:
                if self.closed:
                    client.close()
                    continue
                try:
                    upstream = self.socket.create_connection(("127.0.0.1", self.target), timeout=5)
                    upstream.settimeout(None)
                except OSError:
                    client.close()
                    continue
                self.conns += [client, upstream]
            for src, dst in ((client, upstream), (upstream, client)):
                threading.Thread(target=self.pump, args=(src, dst), daemon=True).start()

    def pump(self, src, dst):
        try:
            while True:
                data = src.recv(65536)
                if not data:
                    break
                dst.sendall(data)
        except OSError:
            pass
        for s in (src, dst):
            try:
                s.shutdown(self.socket.SHUT_RDWR)
            except OSError:
                pass

    def cut(self):
        with self.lock:
            self.closed = True
            conns, self.conns = self.conns, []
        for s in conns:
            try:
                s.shutdown(self.socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()

    def open(self):
        with self.lock:
            self.closed = False

    def stop(self):
        self.cut()
        self.server.close()


def wait_for(fn, timeout, every=0.5):
    deadline = time.time() + timeout
    while True:
        v = fn()
        if v or time.time() >= deadline:
            return v
        time.sleep(every)


# ---------------------------------------------------------------- environment


def docker_env(docker_host):
    env = dict(os.environ)
    env.pop("DOCKER_HOST", None)
    if docker_host:
        env["DOCKER_HOST"] = docker_host
    return env


def revision():
    with open(os.path.join(ROOT, "pom.xml"), encoding="utf-8") as f:
        return re.search(r"<revision>([^<]+)</revision>", f.read()).group(1)


def java_bin():
    if os.environ.get("JLLM_JAVA"):
        return os.environ["JLLM_JAVA"]
    if os.environ.get("JAVA_HOME"):
        exe = os.path.join(os.environ["JAVA_HOME"], "bin", "java.exe" if os.name == "nt" else "java")
        if os.path.exists(exe):
            return exe
    return "java"


def java_major(java):
    out = subprocess.run([java, "-version"], capture_output=True, text=True).stderr
    m = re.search(r'version "(\d+)', out)
    return int(m.group(1)) if m else 0


def build():
    mvn = "mvn.cmd" if os.name == "nt" else "mvn"
    subprocess.run([mvn, "-B", "-ntp", "-q", "-DskipTests", "-pl",
                    "jllm-web,libs/frameworks/jllm-sql-spring-starter,libs/frameworks/jllm-cluster-redis-spring-starter",
                    "-am", "package"], cwd=ROOT, check=True)


def stage(work, version):
    """lib-ext/sql and lib-ext/cluster as in the container image, plus the PostgreSQL driver folder."""
    jar = os.path.join(ROOT, "jllm-web", "target", f"jllm-web-{version}.jar")
    sql = os.path.join(ROOT, "libs", "frameworks", "jllm-sql-spring-starter", "target")
    clu = os.path.join(ROOT, "libs", "frameworks", "jllm-cluster-redis-spring-starter", "target")
    need = [jar, os.path.join(sql, f"jllm-sql-spring-starter-{version}.jar"), os.path.join(sql, "lib-sql"),
            os.path.join(clu, f"jllm-cluster-redis-spring-starter-{version}.jar"), os.path.join(clu, "lib-cluster")]
    missing = [p for p in need if not os.path.exists(p)]
    if missing:
        sys.exit("missing build output (run with --build): " + ", ".join(missing))
    drivers = sorted(glob.glob(os.path.join(ROOT, ".downloaded-libs", "postgres", "*", "postgresql-*.jar")))
    if not drivers:
        sys.exit("no PostgreSQL driver in .downloaded-libs/postgres: run dist/template/fetch-sql-driver.sh (or .ps1) postgres")
    out = {"jar": jar, "sql": os.path.join(work, "lib-ext", "sql"), "cluster": os.path.join(work, "lib-ext", "cluster"),
           "drivers": os.path.dirname(drivers[-1])}
    os.makedirs(out["sql"])
    os.makedirs(out["cluster"])
    for f in [need[1]] + glob.glob(os.path.join(sql, "lib-sql", "*.jar")):
        shutil.copy(f, out["sql"])
    for f in [need[3]] + glob.glob(os.path.join(clu, "lib-cluster", "*.jar")):
        shutil.copy(f, out["cluster"])
    return out


class Services:
    """The compose project of Redis, PostgreSQL and MinIO."""

    def __init__(self, work, env):
        self.env = dict(env)
        self.pg_password = secrets.token_hex(12)
        self.s3_access = "jllmcluster"
        self.s3_secret = secrets.token_hex(16)
        self.env.update({"CLUSTER_REDIS_PORT": str(REDIS_PORT), "CLUSTER_PG_PORT": str(PG_PORT),
                         "CLUSTER_S3_PORT": str(S3_PORT), "CLUSTER_PG_PASSWORD": self.pg_password,
                         "CLUSTER_S3_ACCESS": self.s3_access, "CLUSTER_S3_SECRET": self.s3_secret})

    def compose(self, *args, check=True, capture=False):
        return subprocess.run(["docker", "compose", "-p", PROJECT, "-f", COMPOSE, *args], env=self.env, check=check,
                              text=True, capture_output=capture)

    def docker(self, *args, check=False):
        return subprocess.run(["docker", *args], env=self.env, check=check, text=True, capture_output=True)

    def up(self):
        self.compose("up", "-d", "--wait")
        wait_for(lambda: http_status(f"http://127.0.0.1:{S3_PORT}/minio/health/ready") == 200, 60)
        s3_create_bucket(f"http://127.0.0.1:{S3_PORT}", BUCKET, self.s3_access, self.s3_secret)

    def down(self):
        self.compose("down", "-v", "--remove-orphans", check=False)

    def container(self, service):
        return self.compose("ps", "-q", service, capture=True).stdout.strip()

    def redis(self, *args):
        r = self.docker("exec", self.container("redis"), "redis-cli", "--raw", *args)
        return r.stdout.strip()

    def lease_owner(self, name):
        """The owner of a cluster lease (`jllm:l:<name>`), or '' when nobody holds it."""
        return self.redis("GET", f"{PREFIX}l:{name}")


def http_status(url):
    try:
        with urllib.request.urlopen(url, timeout=3) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code
    except Exception:
        return 0


def s3_create_bucket(endpoint, bucket, access, secret, region="us-east-1"):
    """PUT bucket, signed with AWS Signature Version 4 (path style); an existing bucket is fine."""
    host = endpoint.split("://", 1)[1]
    now = datetime.datetime.now(datetime.timezone.utc)
    amz, day = now.strftime("%Y%m%dT%H%M%SZ"), now.strftime("%Y%m%d")
    payload = hashlib.sha256(b"").hexdigest()
    headers = {"host": host, "x-amz-content-sha256": payload, "x-amz-date": amz}
    signed = ";".join(sorted(headers))
    canonical = "\n".join(["PUT", "/" + bucket, "", "".join(f"{k}:{headers[k]}\n" for k in sorted(headers)), signed, payload])
    scope = f"{day}/{region}/s3/aws4_request"
    to_sign = "\n".join(["AWS4-HMAC-SHA256", amz, scope, hashlib.sha256(canonical.encode()).hexdigest()])
    key = ("AWS4" + secret).encode()
    for part in (day, region, "s3", "aws4_request"):
        key = hmac.new(key, part.encode(), hashlib.sha256).digest()
    sig = hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()
    req = urllib.request.Request(f"{endpoint}/{bucket}", method="PUT", data=b"", headers={
        "x-amz-content-sha256": payload, "x-amz-date": amz,
        "Authorization": f"AWS4-HMAC-SHA256 Credential={access}/{scope}, SignedHeaders={signed}, Signature={sig}"})
    try:
        urllib.request.urlopen(req, timeout=10).close()
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        if "BucketAlreadyOwnedByYou" not in body:
            raise RuntimeError(f"bucket {bucket} not created: {e.code} {body}")


class Node:
    """One jllm-web process."""

    def __init__(self, name, port, work, java, staged, services, env, pg_port=PG_PORT, redis_port=REDIS_PORT):
        self.name, self.port = name, port
        self.pg_port, self.redis_port = pg_port, redis_port
        self.base = f"http://127.0.0.1:{port}"
        self.dir = os.path.join(work, name)
        self.java, self.staged, self.services, self.env = java, staged, services, env
        self.proc = None
        self.log = None
        self.starts = 0

    def start(self):
        os.makedirs(self.dir, exist_ok=True)
        self.starts += 1
        self.log = open(os.path.join(self.dir, f"node-{self.starts}.log"), "w", encoding="utf-8", errors="replace")
        s = self.staged
        args = [self.java, "-Dloader.path=" + ",".join([s["sql"], s["cluster"]]), "-jar", s["jar"],
                f"--server.port={self.port}", "--server.address=127.0.0.1",
                f"--jllm.webauth-dir={os.path.join(self.dir, 'webauth')}",
                f"--jllm.chats-dir={os.path.join(self.dir, 'chats')}",
                "--jllm.store=sql", f"--jllm.sql.url=jdbc:postgresql://127.0.0.1:{self.pg_port}/jllm",
                "--jllm.sql.user=jllm", "--jllm.sql.password=${CLUSTER_PG_PASSWORD}",
                f"--jllm.sql.driver-dir={s['drivers']}",
                "--jllm.cluster=redis", f"--jllm.cluster.redis.url=redis://127.0.0.1:{self.redis_port}/0",
                f"--jllm.cluster.node-id={self.name}",
                "--jllm.user-expiry-sweep-minutes=1"]
        self.proc = subprocess.Popen(args, cwd=self.dir, env=self.env, stdout=self.log, stderr=subprocess.STDOUT)

    def live(self, timeout=180):
        def ok():
            if self.proc.poll() is not None:
                raise RuntimeError(f"{self.name} exited with {self.proc.returncode}: see {self.log.name}")
            return http_status(self.base + "/api/health/live") == 200
        return wait_for(ok, timeout, 1)

    def ready(self):
        return http_status(self.base + "/api/health/ready")

    def kill(self):
        """A crash: no shutdown hook, no lease given back."""
        if self.proc and self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait(30)

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(60)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        if self.log:
            self.log.close()

    def restart_after_death(self):
        """Starts the node again under the same id once its liveness lease expired (a live id is refused)."""
        gone = wait_for(lambda: self.services.lease_owner(f"node:{self.name}") == "", 30)
        if not gone:
            raise RuntimeError(f"the liveness lease of {self.name} did not expire")
        self.start()
        self.live()


class Client:
    """One signed-in session; the cookie works on every node (sessions are in SQL)."""

    def __init__(self):
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def call(self, node, method, path, body=None, timeout=30):
        req = urllib.request.Request(node.base + path, method=method,
                                     data=None if body is None else json.dumps(body).encode(),
                                     headers={"Content-Type": "application/json"})
        try:
            with self.opener.open(req, timeout=timeout) as r:
                status, raw = r.status, r.read()
        except urllib.error.HTTPError as e:
            status, raw = e.code, e.read()
        try:
            return status, json.loads(raw) if raw else None
        except ValueError:
            return status, raw.decode("utf-8", "replace")

    def login(self, node, user, password):
        return self.call(node, "POST", "/api/login", {"id": user, "password": password})[0]

    def new_chat(self, node):
        s, b = self.call(node, "POST", "/api/chat", {})
        if s != 200:
            raise RuntimeError(f"new chat on {node.name}: {s} {b}")
        return b["chatId"]

    def send(self, node, chat, text):
        return self.call(node, "POST", f"/api/chat/{chat}/messages", {"text": text})

    def stream(self, node, chat, after=0):
        """Iterates (id, type, data) of the chat's SSE stream; ends when the connection ends."""
        req = urllib.request.Request(f"{node.base}/api/chat/{chat}/events?after={after}",
                                     headers={"Accept": "text/event-stream"})
        sid, etype, data = None, None, []
        with self.opener.open(req, timeout=120) as r:
            for raw in r:
                line = raw.decode("utf-8", "replace").rstrip("\r\n")
                if line.startswith("id:"):
                    sid = line[3:].strip()
                elif line.startswith("event:"):
                    etype = line[6:].strip()
                elif line.startswith("data:"):
                    data.append(line[5:].lstrip())
                elif line == "":
                    if etype:
                        try:
                            d = json.loads("\n".join(data)) if data else {}
                        except ValueError:
                            d = {}
                        yield (int(sid) if sid and sid.isdigit() else None), etype, \
                            (d.get("data", d) if isinstance(d, dict) else d)
                    sid, etype, data = None, None, []


class Watch(threading.Thread):
    """Reads a chat's stream in the background until the run that started with `text` (or a taken-over one) ends.

    The stream replays the chat from event `after`, so the run's own events are those from its `run_started` on. A tool
    confirmation the run asks for (once a chat holds tool output, the injection guard confirms the next shell call even
    when the role's approval is off) is answered yes, as the user would."""

    def __init__(self, client, node, chat, text=None, after=0, started=False):
        super().__init__(daemon=True)
        self.client, self.node, self.chat, self.text, self.after = client, node, chat, text, after
        self.events, self.error, self.done = [], None, threading.Event()
        self.started_run = started
        self.start_at = 0
        self.connected = threading.Event()

    def run(self):
        try:
            self.connected.set()
            for sid, etype, data in self.client.stream(self.node, self.chat, self.after):
                self.events.append((sid, etype, data))
                if etype == "run_started" and (self.text is None or (isinstance(data, dict) and data.get("text") == self.text)):
                    self.started_run = True
                    self.start_at = len(self.events) - 1
                if etype == "run_failover" and not self.started_run and self.text is None:
                    self.started_run = True
                    self.start_at = len(self.events) - 1
                if etype == "approval_request" and self.started_run and isinstance(data, dict) \
                        and data.get("type") == "tool" and data.get("id"):
                    self.client.call(self.node, "POST", f"/api/chat/{self.chat}/approvals/{data['id']}", {"approved": True})
                if etype == "run_finished" and self.started_run:
                    self.done.set()
                    return
        except Exception as e:  # the node died under the stream
            self.error = e
        finally:
            self.connected.set()
            self.done.set()

    def types(self):
        return [t for _, t, _ in self.events]

    def last_id(self):
        ids = [i for i, _, _ in self.events if i is not None]
        return max(ids) if ids else 0

    def text_out(self):
        return "".join((d.get("text") or d.get("delta") or "") for _, t, d in self.events[self.start_at:]
                       if t in ("text", "text_delta") and isinstance(d, dict))

    def tool_results(self):
        """The tool results of this run (not of earlier runs the stream replayed)."""
        return [json.dumps(d) for _, t, d in self.events[self.start_at:] if t == "tool_result"]

    def finished(self):
        return self.started_run and "run_finished" in [t for _, t, _ in self.events[self.start_at:]]


def run_on(client, send_node, watch_node, chat, text, timeout=90):
    """Sends `text` on one node and watches the run end from another; returns the watch."""
    w = Watch(client, watch_node, chat, text)
    w.start()
    w.connected.wait(10)
    time.sleep(0.3)
    s, b = client.send(send_node, chat, text)
    if s >= 300:
        w.error = RuntimeError(f"send refused: {s} {b}")
        return w
    w.done.wait(timeout)
    return w


# ---------------------------------------------------------------- scenarios


def all_ready(nodes, status=200):
    return all(n.ready() == status for n in nodes.values())


def setup_cluster(admin, a, b, svc, s3_port=S3_PORT):
    s = admin.login(a, "admin", "admin")
    check("admin signs in on node-a", s == 200, s)
    s, me = admin.call(b, "GET", "/api/me")
    check("the session of node-a is valid on node-b (sessions in SQL)", s == 200, (s, me))

    s, r = admin.call(a, "PUT", f"/api/admin/providers/{PROVIDER}", {"type": "fake", "model": "echo", "latencyMs": LATENCY_MS})
    check("fake provider stored on node-a", s == 200, (s, r))
    s, r = admin.call(a, "PUT", "/api/admin/providers/_default", {"name": PROVIDER})
    check("fake provider is the default (node-a)", s == 200, (s, r))
    seen = wait_for(lambda: PROVIDER in json.dumps(admin.call(b, "GET", "/api/admin/providers")[1]), 10)
    check("node-b sees the provider stored on node-a", seen)
    check("both nodes ready (Redis, SQL, provider)", wait_for(lambda: a.ready() == 200 and b.ready() == 200, 30),
          (a.ready(), b.ready()))

    s, r = admin.call(a, "PUT", "/api/admin/sandbox/snapshots", {"settings": {
        "backend": "s3", "perStep": True,
        "s3": {"endpoint": f"http://127.0.0.1:{s3_port}", "region": "us-east-1", "bucket": BUCKET, "prefix": "jllm/",
               "accessKey": svc.s3_access, "secretKey": "env:CLUSTER_S3_SECRET", "pathStyle": True}}})
    check("snapshot store on MinIO put in force from node-a", s == 200 and isinstance(r, dict) and r.get("ok"), (s, r))
    moved = wait_for(lambda: (admin.call(b, "GET", "/api/admin/sandbox/snapshots")[1] or {}).get("backend") == "s3", 15)
    check("node-b uses the same snapshot store", moved)
    check("both nodes ready with the snapshot store", wait_for(lambda: a.ready() == 200 and b.ready() == 200, 30))

    s, r = admin.call(a, "POST", "/api/admin/roles", {"name": ROLE, "tools": ["bash"], "approval": "off",
                                                      "sandbox": {"kind": "docker-open", "scope": "chat"}})
    check("role with a docker sandbox created", s in (200, 201), (s, r))
    s, r = admin.call(b, "POST", "/api/admin/users", {"id": USER, "name": USER, "role": ROLE, "password": PW})
    check("user created on node-b", s in (200, 201), (s, r))


def lockout(admin, a, b):
    probe = Client()
    for _ in range(3):
        probe.login(a, USER, "wrong-password-1")
    s = Client().login(b, USER, PW)
    check("3 failed sign-ins on node-a lock the login on node-b", s != 200, s)
    s, r = admin.call(b, "POST", f"/api/admin/users/{USER}/unlock")
    check("unlock on node-b", s == 200, (s, r))
    check("the user signs in on node-a after the unlock", Client().login(a, USER, PW) == 200)


def kill_switch(admin, user, a, b):
    s, r = admin.call(a, "PUT", "/api/admin/runs", {"disabled": True, "message": "cluster test"})
    check("runs disabled on node-a", s == 200, (s, r))
    chat = user.new_chat(b)
    refused = wait_for(lambda: user.send(b, chat, "blocked?")[0] >= 400, 10)
    check("node-b refuses a run while runs are disabled", refused)
    s, r = admin.call(b, "PUT", "/api/admin/runs", {"disabled": False})
    check("runs enabled again on node-b", s == 200, (s, r))
    w = None

    def runs_again():
        nonlocal w
        w = run_on(user, a, a, user.new_chat(a), "enabled again", 60)
        return w.finished()
    check("node-a runs again", wait_for(runs_again, 15, 1), w and (w.types(), w.error))


def watch_elsewhere(user, a, b):
    chat = user.new_chat(a)
    w = run_on(user, a, b, chat, "hello from the cluster test", 60)
    check("a run sent to node-a is watched to its end from node-b", w.finished() and not w.error, (w.types(), w.error))
    check("node-b streams the answer of node-a's run", "hello from the cluster test" in w.text_out(), w.text_out())


def failover(user, nodes, svc):
    a, b = nodes["node-a"], nodes["node-b"]
    chat = user.new_chat(a)
    text = "failover " + " ".join(f"word{i}" for i in range(60))
    first = Watch(user, a, chat, text)
    first.start()
    first.connected.wait(10)
    time.sleep(0.3)
    s, r = user.send(a, chat, text)
    check("long run started on node-a", s < 300, (s, r))
    streaming = wait_for(lambda: "text_delta" in first.types() or "text" in first.types(), 30, 0.2)
    check("node-a streams the run before it dies", streaming, first.types())
    t0 = time.time()
    a.kill()
    first.done.wait(15)
    gone = wait_for(lambda: svc.lease_owner("node:node-a") == "", 20)
    check("the liveness lease of the killed node expires", gone, svc.lease_owner("node:node-a"))
    after = first.last_id()
    second = Watch(user, b, chat, None, after=after, started=True)
    second.start()
    second.done.wait(120)
    took = round(time.time() - t0, 1)
    types = second.types()
    fo = next((d for _, t, d in second.events if t == "run_failover"), None)
    check("node-b takes the run over (run_failover from node-a)", isinstance(fo, dict) and fo.get("from") == "node-a",
          (fo, types))
    check("the taken-over run finishes on node-b", "run_finished" in types, (types, second.error, took))
    ids = [i for i, _, _ in second.events if i is not None]
    check("a client reconnecting to node-b catches up after its last event id", ids and min(ids) > after,
          (after, ids[:5]))
    s, c = user.call(b, "GET", f"/api/chat/{chat}")
    check("the stored chat ends with the answer", s == 200 and "word59" in json.dumps(c)[-4000:], s)
    metrics["failoverRunFinishedSeconds"] = took
    print(f"     failover: run finished {took} s after the kill", flush=True)
    a.restart_after_death()
    check("node-a restarts under the same id", a.ready() in (200, 503))


def sandbox_takeover(admin, user, nodes):
    a, b = nodes["node-a"], nodes["node-b"]
    chat = user.new_chat(a)
    canned = [
        "ok",
        {"toolUses": [{"name": "bash", "input": {"command": "echo cluster-ok > probe.txt && cat probe.txt"}}]},
        "written",
        {"toolUses": [{"name": "bash", "input": {"command": "cat probe.txt"}}]},
        "read",
    ]
    w = run_on(user, a, a, chat, "!cannedlist " + json.dumps(canned), 60)
    check("canned tool calls loaded", w.finished(), (w.types(), w.error))
    w = run_on(user, a, a, chat, "write the probe", 180)
    res = " ".join(w.tool_results())
    check("node-a runs bash in the chat's container", w.finished() and "cluster-ok" in res, (w.types(), res, w.error))
    snaps = wait_for(lambda: admin.call(b, "GET", f"/api/admin/sandbox/snapshots/chats/{chat}")[1], 30)
    check("the step snapshot is in the MinIO store, listed from node-b",
          isinstance(snaps, list) and snaps and all(r.get("backend") == "s3" for r in snaps), snaps)
    a.kill()
    w = run_on(user, b, b, chat, "read the probe", 180)
    res = " ".join(w.tool_results())
    check("node-b reaches the container of the dead node-a (file still there)",
          w.finished() and "cluster-ok" in res, (w.types(), res, w.error))
    a.restart_after_death()


def redis_outage(nodes, svc):
    svc.compose("stop", "redis")
    down = wait_for(lambda: all(n.ready() == 503 for n in nodes.values()), 20)
    check("Redis down: no node is ready", down, {n.name: n.ready() for n in nodes.values()})
    svc.compose("start", "redis")
    up = wait_for(lambda: all(n.ready() == 200 for n in nodes.values()), 60)
    check("Redis back: every node is ready again", up, {n.name: n.ready() for n in nodes.values()})


def leader_change(nodes, svc):
    job = "leader:user-expiry"
    owner = wait_for(lambda: svc.lease_owner(job), 100, 2)
    check("one node leads the user expiry sweep", owner in nodes, owner)
    if owner not in nodes:
        return
    nodes[owner].kill()
    moved = wait_for(lambda: svc.lease_owner(job) in nodes and svc.lease_owner(job) != owner, 180, 2)
    check(f"the sweep leadership moves to another node after {owner} dies", moved, svc.lease_owner(job))
    nodes[owner].restart_after_death()


def postgres_outage(user, nodes, gate):
    a, b, c = nodes["node-a"], nodes["node-b"], nodes["node-c"]
    chat = user.new_chat(a)
    w = run_on(user, a, b, chat, "before the database outage", 60)
    check("a run finishes before the PostgreSQL outage", w.finished(), (w.types(), w.error))
    gate.cut()
    down = wait_for(lambda: all_ready(nodes, 503), 30)
    check("PostgreSQL cut: no node is ready", down, {n.name: n.ready() for n in nodes.values()})
    t0 = time.time()
    gate.open()
    up = wait_for(lambda: all_ready(nodes), 90)
    metrics["postgresBackReadySeconds"] = round(time.time() - t0, 1)
    check("PostgreSQL back: every node is ready again", up, {n.name: n.ready() for n in nodes.values()})
    s, body = user.call(c, "GET", f"/api/chat/{chat}")
    check("the chat stored before the outage is intact (read from node-c)",
          s == 200 and "before the database outage" in json.dumps(body), s)
    w = run_on(user, c, a, chat, "after the database outage", 60)
    check("a run in the same chat finishes after the outage", w.finished() and "after the database outage" in w.text_out(),
          (w.types(), w.error))


def snapshot_store_outage(admin, user, nodes, gate):
    a, b = nodes["node-a"], nodes["node-b"]
    chat = user.new_chat(a)
    canned = [
        "ok",
        {"toolUses": [{"name": "bash", "input": {"command": "echo store-down > during.txt && cat during.txt"}}]},
        "written while the store is down",
        {"toolUses": [{"name": "bash", "input": {"command": "echo store-up > after.txt && cat after.txt"}}]},
        "written after",
    ]
    w = run_on(user, a, a, chat, "!cannedlist " + json.dumps(canned), 60)
    check("canned tool calls loaded (snapshot store outage)", w.finished(), (w.types(), w.error))
    gate.cut()
    down = wait_for(lambda: all_ready(nodes, 503), 30)
    check("snapshot store cut: no node is ready", down, {n.name: n.ready() for n in nodes.values()})
    w = run_on(user, a, a, chat, "write while the store is down", 180)
    res = " ".join(w.tool_results())
    check("a sandbox run finishes while its step snapshot cannot be stored (a failed snapshot is a warning)",
          w.finished() and "store-down" in res, (w.types(), res, w.error))
    gate.open()
    up = wait_for(lambda: all_ready(nodes), 60)
    check("snapshot store back: every node is ready again", up, {n.name: n.ready() for n in nodes.values()})
    w = run_on(user, a, a, chat, "write after the store is back", 180)
    check("a sandbox run after the outage finishes", w.finished() and "store-up" in " ".join(w.tool_results()),
          (w.types(), w.error))
    snaps = wait_for(lambda: admin.call(b, "GET", f"/api/admin/sandbox/snapshots/chats/{chat}")[1], 30)
    check("snapshots are stored again after the outage", isinstance(snaps, list) and len(snaps) > 0, snaps)


def redis_partition(user, nodes, gate):
    """node-c loses Redis but stays alive with a run in flight: another node takes the run over."""
    a, c = nodes["node-a"], nodes["node-c"]
    chat = user.new_chat(c)
    text = "partition " + " ".join(f"word{i}" for i in range(60))
    w = Watch(user, a, chat, text)
    w.start()
    w.connected.wait(10)
    time.sleep(0.3)
    s, r = user.send(c, chat, text)
    check("long run started on node-c", s < 300, (s, r))
    streaming = wait_for(lambda: "text_delta" in w.types() or "text" in w.types(), 30, 0.2)
    check("node-a streams node-c's run before the cut", streaming, w.types())
    t0 = time.time()
    gate.cut()
    notready = wait_for(lambda: c.ready() == 503, 20)
    check("node-c cut from Redis: node-c is not ready", notready, c.ready())
    check("the other nodes stay ready", nodes["node-a"].ready() == 200 and nodes["node-b"].ready() == 200)
    w.done.wait(120)
    fo = next((d for _, t, d in w.events if t == "run_failover"), None)
    check("another node takes the run of the cut-off node-c over (run_failover from node-c)",
          isinstance(fo, dict) and fo.get("from") == "node-c", (fo, w.types(), w.error))
    check("the taken-over run finishes", w.finished(), (w.types(), w.error))
    metrics["partitionRunFinishedSeconds"] = round(time.time() - t0, 1)
    gate.open()
    back = wait_for(lambda: c.ready() == 200, 60)
    check("node-c reaches Redis again and is ready", back, c.ready())
    time.sleep(20)   # node-c's own copy of the run ends on its own (60 words at the fake model's pace)
    s, body = user.call(a, "GET", f"/api/chat/{chat}")
    check("the stored chat ends with the answer", s == 200 and "word59" in json.dumps(body)[-4000:], s)
    w2 = run_on(user, c, a, chat, "after the partition", 60)
    check("node-c runs again in the same chat", w2.finished() and "after the partition" in w2.text_out(),
          (w2.types(), w2.error))


def user_cleanup(admin, a, svc):
    s, r = admin.call(a, "DELETE", f"/api/admin/users/{USER}", timeout=120)
    check("the test user is deleted", s in (200, 204), (s, r))
    left = svc.docker("ps", "-aq", "--filter", f"label=jllm.user={USER}").stdout.strip()
    check("the deleted user leaves no container", left == "", left)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--build", action="store_true")
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--docker-host")
    ap.add_argument("--report")
    o = ap.parse_args()
    java = java_bin()
    if java_major(java) < 21:
        sys.exit(f"{java} is not a JDK 21 or later: set JLLM_JAVA or JAVA_HOME")
    if o.build:
        build()
    work = tempfile.mkdtemp(prefix="jllm-cluster-")
    print(f"work folder {work}", flush=True)
    svc = Services(work, docker_env(o.docker_host))
    nodes, gates, staged = {}, {}, None
    try:
        staged = stage(work, revision())
        svc.up()
        gates = {"pg": Gate(PG_GATE, PG_PORT), "s3": Gate(S3_GATE, S3_PORT), "redis-c": Gate(REDIS_C_GATE, REDIS_PORT)}
        for g in gates.values():
            g.start()
        env = dict(svc.env)
        env["JLLM_TOKEN_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode()
        env["JLLM_SNAPSHOT_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode()
        for name, port in NODES.items():
            nodes[name] = Node(name, port, work, java, staged, svc, env, pg_port=PG_GATE,
                               redis_port=REDIS_C_GATE if name == "node-c" else REDIS_PORT)
            nodes[name].start()
            nodes[name].live()        # one after the other: the first creates the schema
        a, b = nodes["node-a"], nodes["node-b"]
        check(f"{len(nodes)} nodes live on one Redis and one PostgreSQL", True)
        admin, user = Client(), Client()
        setup_cluster(admin, a, b, svc, S3_GATE)
        check("every node ready", wait_for(lambda: all_ready(nodes), 30), {n.name: n.ready() for n in nodes.values()})
        lockout(admin, a, b)
        check("the user signs in on node-b", user.login(b, USER, PW) == 200)
        kill_switch(admin, user, a, b)
        watch_elsewhere(user, a, b)
        failover(user, nodes, svc)
        sandbox_takeover(admin, user, nodes)
        redis_outage(nodes, svc)
        postgres_outage(user, nodes, gates["pg"])
        snapshot_store_outage(admin, user, nodes, gates["s3"])
        redis_partition(user, nodes, gates["redis-c"])
        if not o.quick:
            leader_change(nodes, svc)
        user_cleanup(admin, a, svc)
    except Exception as e:  # report what was reached, then clean up
        check("scenario ran to the end", False, repr(e))
    finally:
        if o.report:
            write_report(o.report, "cluster_nodes.py" + (" --quick" if o.quick else ""), staged and staged["jar"], svc.env)
        if o.keep:
            print(f"kept: services (compose project {PROJECT}), nodes {[n.base for n in nodes.values()]}, {work}")
        else:
            for n in nodes.values():
                n.stop()
            for g in gates.values():
                g.stop()
            svc.down()
            # containers of a scenario that stopped before the user was deleted
            for cid in svc.docker("ps", "-aq", "--filter", f"label=jllm.user={USER}").stdout.split():
                svc.docker("rm", "-f", "-v", cid)
            if not failed():
                shutil.rmtree(work, ignore_errors=True)
            else:
                print(f"node logs kept in {work}")
    print(f"\n{len(results) - len(failed())} passed, {len(failed())} failed")
    return 1 if failed() else 0


if __name__ == "__main__":
    sys.exit(main())
