"""Tests of sandbox-agent.py.

Run from the repository root:
    python -m unittest libs/core/jllm-harness-sandbox-docker/src/test/python/test_sandbox_agent.py -v

The daemon runs as a subprocess on a random local port with a temporary workspace; `sh` must be on the PATH.
"""
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

AGENT = (Path(__file__).resolve().parents[2] / "main" / "resources" / "org" / "kendar" / "llm" / "harness"
         / "sandbox" / "sandbox-agent.py")
TOKEN = ""  # made by the daemon, read from its state dir when it is up
_UNSET = object()


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Base(unittest.TestCase):
    extra_env = {}  # environment of the daemon on top of the defaults (a subclass sets JLLM_EXTERNAL_LINKS)

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.ws = os.path.realpath(cls.tmp.name)
        cls.port = free_port()
        cls.state = tempfile.TemporaryDirectory()
        env = dict(os.environ, JLLM_STATE_DIR=cls.state.name, JLLM_PORT=str(cls.port), JLLM_BIND="127.0.0.1",
                   JLLM_WORKSPACE=cls.ws, **cls.extra_env)
        env.pop("JLLM_TOKEN", None)
        env.pop("JLLM_SCRATCH", None)
        cls.proc = subprocess.Popen([sys.executable, str(AGENT)], env=env, stderr=subprocess.DEVNULL)
        global TOKEN
        for _ in range(100):
            try:
                TOKEN = Path(cls.state.name, "token").read_text()
                cls.call("GET", "/health")
                return
            except Exception:
                time.sleep(0.1)
        raise RuntimeError("daemon did not start")

    @classmethod
    def tearDownClass(cls):
        cls.proc.kill()
        cls.proc.wait()
        cls.tmp.cleanup()
        cls.state.cleanup()

    @classmethod
    def call(cls, method, path, body=None, token=_UNSET, raw=False):
        token = TOKEN if token is _UNSET else token
        data = body if isinstance(body, bytes) else (json.dumps(body).encode() if body is not None else None)
        req = urllib.request.Request("http://127.0.0.1:%d%s" % (cls.port, path), data=data, method=method)
        if token is not None:
            req.add_header("X-Jllm-Token", token)
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                payload = r.read()
                return r.status, cls._decode(payload, raw)
        except urllib.error.HTTPError as e:
            return e.code, cls._decode(e.read(), raw)

    @staticmethod
    def _decode(payload, raw):
        if raw:
            return payload
        if payload[:1] in (b"{", b"["):
            return json.loads(payload)
        return payload.decode()

    def run_cmd(self, command, timeout=30, cwd=None):
        code, r = self.call("POST", "/exec", {"command": command, "cwd": cwd or self.ws, "timeoutSeconds": timeout})
        self.assertEqual(200, code, r)
        code, res = self.call("GET", "/exec/" + r["id"] + "?wait=25")
        self.assertEqual(200, code)
        return r["id"], res


class TokenTest(Base):
    def test_no_token_is_401_and_empty(self):
        for method, path in [("GET", "/health"), ("POST", "/exec"), ("GET", "/file?path=x"), ("GET", "/nothing")]:
            code, body = self.call(method, path, token=None, body={} if method == "POST" else None, raw=True)
            self.assertEqual(401, code, path)
            self.assertEqual(b"", body, path)

    def test_wrong_token_is_401_and_nothing_runs(self):
        marker = os.path.join(self.ws, "should-not-exist")
        code, body = self.call("POST", "/exec", {"command": "touch " + marker, "cwd": self.ws},
                               token="b" * 64, raw=True)
        self.assertEqual((401, b""), (code, body))
        time.sleep(0.3)
        self.assertFalse(os.path.exists(marker))

    def test_right_token(self):
        self.assertEqual(200, self.call("GET", "/health")[0])

    def test_rotate_cert_is_refused_without_tls(self):
        self.assertEqual(409, self.call("POST", "/rotate-cert")[0])

    def raw_request(self, head):
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as s:
            s.sendall(head.encode())
            data = b""
            while True:
                chunk = s.recv(4096)  # the daemon closes the connection: no wait for the announced body
                if not chunk:
                    return data
                data += chunk

    def test_401_does_not_read_the_announced_body(self):
        started = time.time()
        resp = self.raw_request("POST /exec HTTP/1.1\r\nHost: x\r\nContent-Length: 99999999999\r\n\r\n")
        self.assertTrue(resp.startswith(b"HTTP/1.1 401"), resp)
        self.assertLess(time.time() - started, 5)

    def test_oversized_body_is_413_without_reading_it(self):
        resp = self.raw_request("PUT /file?path=big HTTP/1.1\r\nHost: x\r\nX-Jllm-Token: %s\r\n"
                                "Content-Length: 99999999999\r\n\r\n" % TOKEN)
        self.assertTrue(resp.startswith(b"HTTP/1.1 413"), resp)


class LimitsTest(Base):
    extra_env = {"JLLM_MAX_BODY": "1000", "JLLM_MAX_UPLOAD": "5000", "JLLM_MAX_CONNECTIONS": "2",
                 "JLLM_IDLE_TIMEOUT": "2"}

    def raw(self, head, body=b""):
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as s:
            s.sendall(head.encode() + body)
            data = b""
            try:
                while True:
                    chunk = s.recv(4096)
                    if not chunk:
                        return data
                    data += chunk
            except ConnectionError:
                return data

    def test_control_route_body_limit(self):
        resp = self.raw("POST /exec HTTP/1.1\r\nHost: x\r\nX-Jllm-Token: %s\r\nContent-Length: 2000\r\n\r\n" % TOKEN)
        self.assertTrue(resp.startswith(b"HTTP/1.1 413"), resp)

    def test_upload_routes_have_their_own_limit(self):
        code, _ = self.call("PUT", "/file?path=" + urllib.parse.quote(self.ws + "/up.bin"), b"x" * 3000)
        self.assertEqual(200, code)
        resp = self.raw("PUT /file?path=big HTTP/1.1\r\nHost: x\r\nX-Jllm-Token: %s\r\nContent-Length: 6000\r\n\r\n"
                        % TOKEN)
        self.assertTrue(resp.startswith(b"HTTP/1.1 413"), resp)

    def test_idle_connection_is_dropped(self):
        started = time.time()
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as s:
            self.assertEqual(b"", s.recv(10))  # the daemon closes it after JLLM_IDLE_TIMEOUT
        self.assertLess(time.time() - started, 8)

    def test_connection_cap(self):
        held = [socket.create_connection(("127.0.0.1", self.port), timeout=10) for _ in range(2)]
        try:
            time.sleep(0.3)
            resp = self.raw("GET /health HTTP/1.1\r\nHost: x\r\nX-Jllm-Token: %s\r\n\r\n" % TOKEN)
            self.assertEqual(b"", resp)  # over the cap: closed without an answer
        finally:
            for c in held:
                c.close()
        time.sleep(0.5)
        self.assertEqual(200, self.call("GET", "/health")[0])  # the slots are free again


class ExecTest(Base):
    def test_output_and_exit_code(self):
        _, res = self.run_cmd("echo hi; echo err 1>&2; exit 3")
        self.assertEqual(3, res["exitCode"])
        self.assertIn("hi", res["stdout"])
        self.assertIn("err", res["stdout"])
        self.assertFalse(res["timedOut"])

    def test_token_not_in_command_environment(self):
        _, res = self.run_cmd("env")
        self.assertNotIn(TOKEN, res["stdout"])
        self.assertNotIn("JLLM_TOKEN", res["stdout"])

    def test_cwd_and_fresh_shell(self):
        os.makedirs(os.path.join(self.ws, "sub"), exist_ok=True)
        _, res = self.run_cmd("pwd", cwd=os.path.join(self.ws, "sub"))
        self.assertTrue(res["stdout"].strip().endswith("sub"))
        self.run_cmd("export FOO=bar; cd /")
        _, res = self.run_cmd('echo "[$FOO]"')
        self.assertIn("[]", res["stdout"])

    def test_files_persist_between_commands(self):
        self.run_cmd("echo one > persisted.txt")
        _, res = self.run_cmd("cat persisted.txt")
        self.assertIn("one", res["stdout"])

    def test_timeout_kills(self):
        started = time.time()
        _, res = self.run_cmd("sleep 30", timeout=1)
        self.assertTrue(res["timedOut"])
        self.assertLess(time.time() - started, 15)

    def test_delete_kills(self):
        code, r = self.call("POST", "/exec", {"command": "sleep 30", "cwd": self.ws, "timeoutSeconds": 60})
        self.assertEqual({"running": True}, self.call("GET", "/exec/" + r["id"])[1])
        self.assertEqual(200, self.call("DELETE", "/exec/" + r["id"])[0])
        self.assertEqual(404, self.call("GET", "/exec/" + r["id"])[0])

    LONG = "i=1; while [ $i -le 20000 ]; do echo line-$i; i=$((i+1)); done"

    def test_long_output_keeps_tail_and_capped_log(self):
        _, res = self.run_cmd(self.LONG)
        self.assertEqual(0, res["exitCode"])
        self.assertTrue(res["stdout"].rstrip().endswith("line-20000"))
        self.assertLessEqual(len(res["stdout"].encode()), 50 * 1024)
        self.assertGreater(res["omittedLines"], 0)
        self.assertTrue(res["logPath"].startswith(os.path.join(self.ws, ".jllm", "scratchpad")))
        log = Path(res["logPath"]).read_bytes()
        self.assertTrue(log.startswith(b"line-1\n"))
        self.assertTrue(log.endswith(b"[log truncated at 51200 bytes]\n"), log[-80:])
        self.assertLessEqual(len(log), 50 * 1024 + 100)

    def test_log_cap_from_the_request(self):
        code, r = self.call("POST", "/exec", {"command": self.LONG, "cwd": self.ws, "timeoutSeconds": 60,
                                              "logMaxBytes": 0})
        self.assertEqual(200, code, r)
        res = self.call("GET", "/exec/" + r["id"] + "?wait=25")[1]
        self.assertEqual(20000, len(Path(res["logPath"]).read_text().splitlines()))

    def test_returns_when_the_shell_exits_although_a_background_job_holds_the_output(self):
        started = time.time()
        eid, res = self.run_cmd("sleep 20 & echo started", timeout=60)
        self.assertLess(time.time() - started, 15)
        self.assertEqual(0, res["exitCode"])
        self.assertFalse(res["timedOut"])
        self.assertIn("started", res["stdout"])
        self.assertEqual(200, self.call("DELETE", "/exec/" + eid)[0])  # the harness releases it: job killed


class FileTest(Base):
    def test_write_read_append_stat(self):
        self.assertEqual(200, self.call("PUT", "/file?path=d/a.txt", b"hello")[0])
        self.assertEqual(200, self.call("PUT", "/file?path=d/a.txt&append=1", b" world")[0])
        self.assertEqual(b"hello world", self.call("GET", "/file?path=d/a.txt", raw=True)[1])
        self.assertEqual(b"world", self.call("GET", "/file?path=d/a.txt&offset=6", raw=True)[1])
        st = self.call("GET", "/stat?path=d/a.txt")[1]
        self.assertEqual(("file", 11), (st["type"], st["size"]))
        self.assertFalse(self.call("GET", "/stat?path=nope")[1]["exists"])
        self.assertEqual("dir", self.call("GET", "/stat?path=d")[1]["type"])

    def test_missing_is_404(self):
        self.assertEqual(404, self.call("GET", "/file?path=missing.txt")[0])

    def test_jail(self):
        for p in ["../x", "a/../../x", "/etc/passwd", "/"]:
            self.assertEqual(400, self.call("GET", "/file?path=" + p)[0], p)
            self.assertEqual(400, self.call("PUT", "/file?path=" + p, b"x")[0], p)

    @unittest.skipUnless(os.name == "posix", "needs symlinks")
    def test_symlink_escape(self):
        os.symlink("/etc", os.path.join(self.ws, "link-out"))
        self.assertEqual(400, self.call("GET", "/file?path=link-out/passwd")[0])

    def test_glob(self):
        for f in ["g/A.java", "g/sub/B.java", "g/sub/c.txt", "Top.java"]:
            self.call("PUT", "/file?path=" + f, b"x")
        hits = self.call("GET", "/glob?pattern=**/*.java")[1].split("\n")
        self.assertIn("Top.java", hits)
        self.assertIn("g/sub/B.java", hits)
        self.assertNotIn("g/sub/c.txt", hits)
        self.assertEqual(["g/A.java"], self.call("GET", "/glob?pattern=g/*.java")[1].split("\n"))

    def test_glob_classes_cannot_leak_into_the_regex(self):
        for f in ["gc/a1.txt", "gc/b2.txt", "gc/x.txt", "secret/key.txt"]:
            self.call("PUT", "/file?path=" + f, b"x")
        q = urllib.parse.quote
        self.assertEqual("gc/a1.txt", self.call("GET", "/glob?pattern=" + q("gc/[a]1.txt"))[1])
        self.assertEqual(["gc/a1.txt", "gc/b2.txt"],
                         self.call("GET", "/glob?pattern=" + q("gc/[a-b][0-9].txt"))[1].split("\n"))
        self.assertEqual("gc/x.txt", self.call("GET", "/glob?pattern=" + q("gc/[!ab]*.txt"))[1])
        self.assertEqual("", self.call("GET", "/glob?pattern=" + q("gc/[.*]"))[1])
        for bad in ["gc/[]{][a],**", "gc/[a/b]", "{a,b"]:
            code, body = self.call("GET", "/glob?pattern=" + q(bad))
            self.assertEqual(400, code, (bad, body))

    def test_grep(self):
        self.call("PUT", "/file?path=gr/x.txt", b"alpha\nbeta needle\n")
        self.call("PUT", "/file?path=gr/y.md", b"needle again\n")
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gr"})[1].split("\n")
        self.assertEqual(["gr/x.txt:2:beta needle", "gr/y.md:1:needle again"], out)
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gr", "glob": "**/*.md"})[1]
        self.assertEqual("gr/y.md:1:needle again", out)
        self.assertEqual(400, self.call("POST", "/grep", {"pattern": "("})[0])

    def test_grep_glob_is_relative_to_path(self):
        self.call("PUT", "/file?path=gp/a.java", b"needle\n")
        self.call("PUT", "/file?path=gp/sub/b.java", b"needle\n")
        self.call("PUT", "/file?path=gp/c.txt", b"needle\n")
        # relative to the searched path: "*.java" is a top-level file of gp only
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gp", "glob": "*.java"})[1]
        self.assertEqual("gp/a.java:1:needle", out)
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gp", "glob": "sub/*.java"})[1]
        self.assertEqual("gp/sub/b.java:1:needle", out)
        # relative to the work dir: still accepted
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gp", "glob": "gp/*.java"})[1]
        self.assertEqual("gp/a.java:1:needle", out)
        # a single file: the glob matches its name
        out = self.call("POST", "/grep", {"pattern": "needle", "path": "gp/c.txt", "glob": "*.txt"})[1]
        self.assertEqual("gp/c.txt:1:needle", out)

    def test_scratch_root(self):
        self.assertEqual(200, self.call("PUT", "/file?root=scratch&path=a1/n.txt", b"s")[0])
        self.assertTrue(os.path.exists(os.path.join(self.ws, ".jllm", "scratchpad", "a1", "n.txt")))
        self.assertEqual(400, self.call("GET", "/file?root=scratch&path=../../x")[0])


class BrowseTest(Base):
    def test_list(self):
        for f in ["ls/b.txt", "ls/a.txt", "ls/.hidden", "ls/dir/x"]:
            self.call("PUT", "/file?path=" + f, b"x")
        self.assertEqual("a.txt\nb.txt\ndir/", self.call("GET", "/list?path=ls")[1])
        self.assertIn(".hidden", self.call("GET", "/list?path=ls&all=1")[1])
        j = self.call("GET", "/list?path=ls&format=json")[1]
        self.assertEqual(["a.txt", "b.txt", "dir"], [e["name"] for e in j["entries"]])
        self.assertTrue(j["entries"][2]["dir"])
        self.assertIn("a.txt", self.call("GET", "/list?path=ls&long=1")[1])
        self.assertEqual("a.txt", self.call("GET", "/list?path=ls/a.txt")[1])
        self.assertEqual(404, self.call("GET", "/list?path=ls/none")[0])

    def test_list_cap(self):
        self.run_cmd("mkdir many && cd many && i=0; while [ $i -lt 1100 ]; do : > f$i; i=$((i+1)); done")
        out = self.call("GET", "/list?path=many")[1].split("\n")
        self.assertEqual(1001, len(out))
        self.assertEqual("... 100 more", out[-1])

    def test_tree_and_download(self):
        self.call("PUT", "/file?path=tr/a/b/c.txt", b"deep")
        t = self.call("GET", "/tree?path=tr&depth=2")[1]
        self.assertIn("a/", t)
        self.assertIn("b/", t)
        self.assertNotIn("c.txt", t)
        self.assertIn("c.txt", self.call("GET", "/tree?path=tr&depth=3")[1])
        self.assertEqual(b"deep", self.call("GET", "/download?path=tr/a/b/c.txt", raw=True)[1])


class ModifyTest(Base):
    def test_mkdir_move_delete(self):
        self.assertEqual(200, self.call("POST", "/mkdir?path=m/sub")[0])
        self.assertEqual(409, self.call("POST", "/mkdir?path=m/sub")[0])
        self.call("PUT", "/file?path=m/sub/f.txt", b"x")
        self.assertEqual(200, self.call("POST", "/move?from=m/sub/f.txt&to=m/g.txt")[0])
        self.assertEqual(409, self.call("POST", "/move?from=m/g.txt&to=m/sub")[0])
        self.assertEqual(404, self.call("GET", "/file?path=m/sub/f.txt")[0])
        self.assertEqual(200, self.call("DELETE", "/file?path=m")[0])
        self.assertFalse(self.call("GET", "/stat?path=m")[1]["exists"])

    def test_cannot_delete_root_or_escape(self):
        self.assertEqual(400, self.call("DELETE", "/file?path=.")[0])
        self.assertEqual(400, self.call("DELETE", "/file?path=../x")[0])
        self.assertEqual(400, self.call("POST", "/move?from=a&to=../b")[0])


class BackupTest(Base):
    def test_backup_and_setup_round_trip(self):
        import io
        import zipfile
        self.call("PUT", "/file?path=bk/a.txt", b"alpha")
        self.call("PUT", "/file?path=bk/sub/b.txt", b"beta")
        self.call("PUT", "/file?root=scratch&path=main/tmp.txt", b"scratch")
        self.call("PUT", "/file?path=.jllm/history/h.txt", b"history")
        self.call("PUT", "/file?path=.jllm/checkpoints/c/1/created.txt", b"x")
        self.run_cmd("printf '#!/bin/sh' > bk/run.sh && chmod +x bk/run.sh")
        code, data = self.call("GET", "/backup", raw=True)
        self.assertEqual(200, code)
        names = zipfile.ZipFile(io.BytesIO(data)).namelist()
        self.assertIn("bk/a.txt", names)
        self.assertIn(".jllm/checkpoints/c/1/created.txt", names)
        self.assertFalse([n for n in names if "scratchpad" in n or "history" in n], names)
        self.assertEqual(200, self.call("DELETE", "/file?path=bk")[0])
        code, res = self.call("POST", "/setup", data)
        self.assertEqual(200, code, res)
        self.assertEqual(b"beta", self.call("GET", "/file?path=bk/sub/b.txt", raw=True)[1])
        if os.name == "posix":
            self.assertTrue(os.access(os.path.join(self.ws, "bk", "run.sh"), os.X_OK))

    def test_backup_and_setup_round_trip_an_upload_over_one_read_chunk(self):
        """do_backup()/do_setup() stream through a SpooledTemporaryFile a chunk at a time instead of buffering the
        whole archive/upload as one `bytes` object; a payload bigger than that chunk size exercises the loop."""
        content = os.urandom(3 * 1024 * 1024)  # bigger than the 1 MiB chunk _body_to_spool() reads at a time
        self.call("PUT", "/file?path=big/file.bin", content)
        code, data = self.call("GET", "/backup", raw=True)
        self.assertEqual(200, code)
        self.assertEqual(200, self.call("DELETE", "/file?path=big")[0])
        code, res = self.call("POST", "/setup", data)
        self.assertEqual(200, code, res)
        self.assertEqual(content, self.call("GET", "/file?path=big/file.bin", raw=True)[1])

    def test_setup_refuses_traversal(self):
        import io
        import zipfile
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("../evil.txt", "x")
        self.assertEqual(400, self.call("POST", "/setup", buf.getvalue())[0])
        self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.ws), "evil.txt")))

    def test_setup_with_replace_puts_the_workspace_back(self):
        self.call("PUT", "/file?path=rp/a.txt", b"before")
        code, data = self.call("GET", "/backup", raw=True)
        self.assertEqual(200, code)
        self.call("PUT", "/file?path=rp/a.txt", b"after")
        self.call("PUT", "/file?path=rp/new.txt", b"made since")
        self.call("PUT", "/file?path=.jllm/scratchpad/main/keep.txt", b"scratch")
        self.call("PUT", "/file?path=.git/HEAD", b"ref: refs/heads/main")
        code, res = self.call("POST", "/setup?replace=", data)
        self.assertEqual(200, code, res)
        self.assertEqual(b"before", self.call("GET", "/file?path=rp/a.txt", raw=True)[1])
        self.assertFalse(self.call("GET", "/stat?path=rp/new.txt")[1]["exists"], "made since: removed")
        self.assertTrue(os.path.exists(os.path.join(self.ws, ".jllm", "scratchpad", "main", "keep.txt")),
                        "left out of snapshots: kept")
        self.assertTrue(os.path.exists(os.path.join(self.ws, ".git", "HEAD")), "left out of snapshots: kept")

    def test_setup_with_replace_of_one_directory_leaves_the_others(self):
        import io
        import zipfile
        self.call("PUT", "/file?path=chat-a/old.txt", b"old")
        self.call("PUT", "/file?path=chat-b/other.txt", b"other chat")
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("chat-a/", "")
            z.writestr("chat-a/restored.txt", "restored")
        code, res = self.call("POST", "/setup?replace=chat-a", buf.getvalue())
        self.assertEqual(200, code, res)
        self.assertFalse(self.call("GET", "/stat?path=chat-a/old.txt")[1]["exists"])
        self.assertEqual(b"restored", self.call("GET", "/file?path=chat-a/restored.txt", raw=True)[1])
        self.assertEqual(b"other chat", self.call("GET", "/file?path=chat-b/other.txt", raw=True)[1])

    def test_setup_with_replace_refuses_a_bad_directory_or_archive_before_removing_anything(self):
        import io
        import zipfile
        self.call("PUT", "/file?path=kept/f.txt", b"kept")
        good = io.BytesIO()
        with zipfile.ZipFile(good, "w") as z:
            z.writestr("x.txt", "x")
        for bad in ("../up", "a/b", ".."):
            self.assertEqual(400, self.call("POST", "/setup?replace=" + urllib.parse.quote(bad), good.getvalue())[0])
        evil = io.BytesIO()
        with zipfile.ZipFile(evil, "w") as z:
            z.writestr("../evil.txt", "x")
        self.assertEqual(400, self.call("POST", "/setup?replace=", evil.getvalue())[0])
        self.assertEqual(b"kept", self.call("GET", "/file?path=kept/f.txt", raw=True)[1])

    def test_backup_needs_token(self):
        self.assertEqual(401, self.call("GET", "/backup", token=None, raw=True)[0])


@unittest.skipUnless(os.name == "posix", "the open-in-root helper needs openat with O_NOFOLLOW (Linux, macOS)")
class OpenInRootTest(Base):
    """Links inside the workspace: followed when they stay inside, refused when they leave it, never raced."""

    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        cls.out_tmp = tempfile.TemporaryDirectory()
        cls.outside = os.path.realpath(cls.out_tmp.name)
        with open(os.path.join(cls.outside, "secret.txt"), "w") as f:
            f.write("SECRET")
        import importlib.util
        os.environ.setdefault("JLLM_WORKSPACE", cls.ws)
        spec = importlib.util.spec_from_file_location("sandbox_agent_under_test", str(AGENT))
        cls.agent = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.agent)

    @classmethod
    def tearDownClass(cls):
        cls.out_tmp.cleanup()
        super().tearDownClass()

    def path(self, name):
        return os.path.join(self.ws, name)

    def test_link_inside_to_inside_is_followed_and_kept(self):
        self.call("PUT", "/file?path=oir/real.txt", b"one")
        os.symlink("real.txt", self.path("oir/alias.txt"))
        self.assertEqual(b"one", self.call("GET", "/file?path=oir/alias.txt", raw=True)[1])
        self.assertEqual(200, self.call("PUT", "/file?path=oir/alias.txt", b"two")[0])
        self.assertTrue(os.path.islink(self.path("oir/alias.txt")))
        with open(self.path("oir/real.txt")) as f:
            self.assertEqual("two", f.read())
        self.assertEqual(["alias.txt", "real.txt"], sorted(os.listdir(self.path("oir"))))  # no temp file left

    def test_directory_link_inside_to_inside_is_followed(self):
        self.call("PUT", "/file?path=oird/real/f.txt", b"in")
        os.symlink("real", self.path("oird/alias"))
        self.assertEqual(b"in", self.call("GET", "/file?path=oird/alias/f.txt", raw=True)[1])
        self.assertEqual(200, self.call("PUT", "/file?path=oird/alias/g.txt", b"new")[0])
        self.assertTrue(os.path.exists(self.path("oird/real/g.txt")))

    def test_link_leaving_the_root_is_refused_for_read_write_and_delete(self):
        os.symlink(self.outside, self.path("oir-dir"))
        os.symlink(os.path.join(self.outside, "secret.txt"), self.path("oir-file"))
        for p in ["oir-dir/secret.txt", "oir-file"]:
            self.assertEqual(400, self.call("GET", "/file?path=" + p)[0], p)
            self.assertEqual(400, self.call("PUT", "/file?path=" + p, b"pwn")[0], p)
        self.assertEqual(400, self.call("PUT", "/file?path=oir-dir/new.txt", b"pwn")[0])
        self.assertEqual(400, self.call("POST", "/mkdir?path=oir-dir/sub")[0])
        with open(os.path.join(self.outside, "secret.txt")) as f:
            self.assertEqual("SECRET", f.read())
        self.assertEqual(["secret.txt"], os.listdir(self.outside))

    def test_delete_removes_a_link_but_never_enters_it(self):
        self.call("PUT", "/file?path=oird-tree/keep/x.txt", b"x")
        os.symlink(self.outside, self.path("oird-tree/keep/out"))
        self.assertEqual(200, self.call("DELETE", "/file?path=oird-tree")[0])
        self.assertFalse(os.path.exists(self.path("oird-tree")))
        self.assertEqual(["secret.txt"], os.listdir(self.outside))

    def test_hard_link_keeps_sharing(self):
        self.call("PUT", "/file?path=oirh/a.txt", b"v1")
        os.link(self.path("oirh/a.txt"), self.path("oirh/b.txt"))
        self.assertEqual(200, self.call("PUT", "/file?path=oirh/a.txt", b"v2")[0])
        with open(self.path("oirh/b.txt")) as f:
            self.assertEqual("v2", f.read())

    def test_write_keeps_permissions(self):
        self.call("PUT", "/file?path=oirp/run.sh", b"#!/bin/sh\n")
        os.chmod(self.path("oirp/run.sh"), 0o755)
        self.call("PUT", "/file?path=oirp/run.sh", b"#!/bin/sh\necho\n")
        self.assertEqual(0o755, os.stat(self.path("oirp/run.sh")).st_mode & 0o777)

    def test_too_many_levels_of_links_is_refused(self):
        self.call("PUT", "/file?path=oirc/target.txt", b"t")
        prev = "target.txt"
        for i in range(45):
            os.symlink(prev, self.path("oirc/l%d" % i))
            prev = "l%d" % i
        self.assertEqual(400, self.call("GET", "/file?path=oirc/" + prev)[0])
        self.assertEqual(b"t", self.call("GET", "/file?path=oirc/l3", raw=True)[1])

    def test_grep_does_not_read_through_a_link_leaving_the_root(self):
        os.symlink(self.outside, self.path("oirg-out"))
        self.call("PUT", "/file?path=oirg/a.txt", b"SECRET of mine\n")
        out = self.call("POST", "/grep", {"pattern": "SECRET"})[1]
        self.assertIn("oirg/a.txt:1:SECRET of mine", out)
        self.assertNotIn("secret.txt", out)

    # the race: the check passed, then a component is swapped for a link; the helper alone must refuse

    def test_helper_refuses_a_directory_swapped_for_a_link(self):
        os.symlink(self.outside, self.path("oirs"))
        real_root = os.path.realpath(self.ws)
        with self.assertRaises(self.agent.HttpError) as ctx:
            self.agent.walk_parent(real_root, ["oirs", "secret.txt"])
        self.assertEqual(400, ctx.exception.code)

    def test_helper_refuses_a_file_swapped_for_a_link(self):
        os.symlink(os.path.join(self.outside, "secret.txt"), self.path("oirf"))
        real_root = os.path.realpath(self.ws)
        fd, name = self.agent.walk_parent(real_root, ["oirf"], follow_final=False)
        try:
            with self.assertRaises(OSError):
                os.open(name, os.O_RDONLY | self.agent.O_NOFOLLOW, dir_fd=fd)
        finally:
            os.close(fd)
        with self.assertRaises(self.agent.HttpError):
            self.agent.walk_parent(real_root, ["oirf"])  # followed: its target leaves the root

    def test_open_in_root_after_a_passed_check(self):
        os.symlink(self.outside, self.path("oirr"))
        original = self.agent.resolve
        # the check as it was before the swap: the lexical path, nothing else
        self.agent.resolve = lambda root, path, must_exist=False, write=False: os.path.join(os.path.realpath(root), path)
        try:
            with self.assertRaises(self.agent.HttpError):
                self.agent.open_in_root(self.ws, "oirr/secret.txt", os.O_RDONLY)
            with self.assertRaises(self.agent.HttpError):
                self.agent.write_file(self.ws, "oirr/planted.txt", b"pwn", False)
            with self.assertRaises(self.agent.HttpError):
                self.agent.delete_path(self.ws, "oirr/secret.txt")
        finally:
            self.agent.resolve = original
        self.assertEqual(["secret.txt"], os.listdir(self.outside))


class ExternalLinksBase(Base):
    """A link that leaves the workspace, with the daemon started for one value of JLLM_EXTERNAL_LINKS."""

    @classmethod
    def setUpClass(cls):
        cls.out_tmp = tempfile.TemporaryDirectory()
        cls.outside = os.path.realpath(cls.out_tmp.name)
        with open(os.path.join(cls.outside, "secret.txt"), "w") as f:
            f.write("SECRET")
        super().setUpClass()
        if os.name == "posix":
            os.symlink(cls.outside, os.path.join(cls.ws, "out-dir"))
            os.symlink(os.path.join(cls.outside, "secret.txt"), os.path.join(cls.ws, "out-file"))

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.out_tmp.cleanup()

    def secret(self):
        with open(os.path.join(self.outside, "secret.txt")) as f:
            return f.read()

    def error(self, response):
        self.assertEqual(400, response[0], response)
        return response[1]["error"]


@unittest.skipUnless(os.name == "posix", "needs symlinks")
class ExternalLinksNoneTest(ExternalLinksBase):
    extra_env = {"JLLM_EXTERNAL_LINKS": "none"}

    def test_everything_through_the_link_is_refused(self):
        for p in ["out-dir/secret.txt", "out-file"]:
            self.assertIn("is a link that leaves the work dir", self.error(self.call("GET", "/file?path=" + p)))
            self.error(self.call("PUT", "/file?path=" + p, b"pwn"))
        self.error(self.call("GET", "/stat?path=out-dir/secret.txt"))
        self.assertEqual("SECRET", self.secret())

    def test_walks_do_not_enter_the_link(self):
        out = self.call("POST", "/grep", {"pattern": "SECRET"})[1]
        self.assertNotIn("secret.txt", out)
        self.assertNotIn("secret.txt", self.call("GET", "/glob?pattern=**/*.txt")[1])


@unittest.skipUnless(os.name == "posix", "needs symlinks")
class ExternalLinksReadTest(ExternalLinksBase):
    extra_env = {"JLLM_EXTERNAL_LINKS": "read"}

    def test_reads_follow_the_link(self):
        self.assertEqual(b"SECRET", self.call("GET", "/file?path=out-dir/secret.txt", raw=True)[1])
        self.assertEqual(b"SECRET", self.call("GET", "/file?path=out-file", raw=True)[1])
        self.assertEqual(200, self.call("GET", "/stat?path=out-dir/secret.txt")[0])

    def test_walks_enter_the_link(self):
        out = self.call("POST", "/grep", {"pattern": "SECRET"})[1]
        self.assertIn("out-dir/secret.txt:1:SECRET", out)
        self.assertIn("out-dir/secret.txt", self.call("GET", "/glob?pattern=**/*.txt")[1])

    def test_writes_name_the_setting(self):
        for p in ["out-dir/secret.txt", "out-file", "out-dir/new.txt"]:
            self.assertIn("files.externalLinks is read", self.error(self.call("PUT", "/file?path=" + p, b"pwn")))
        self.assertIn("files.externalLinks", self.error(self.call("POST", "/mkdir?path=out-dir/sub")))
        self.assertIn("files.externalLinks", self.error(self.call("DELETE", "/file?path=out-dir/secret.txt")))
        self.assertIn("files.externalLinks", self.error(self.call("POST", "/move?from=out-dir/secret.txt&to=x.txt")))
        self.assertEqual("SECRET", self.secret())
        self.assertEqual(["secret.txt"], os.listdir(self.outside))


@unittest.skipUnless(os.name == "posix", "needs symlinks")
class ExternalLinksReadWriteTest(ExternalLinksBase):
    extra_env = {"JLLM_EXTERNAL_LINKS": "readwrite"}

    def test_writes_follow_the_link(self):
        self.assertEqual(200, self.call("PUT", "/file?path=out-dir/new.txt", b"made")[0])
        with open(os.path.join(self.outside, "new.txt")) as f:
            self.assertEqual("made", f.read())
        self.assertEqual(200, self.call("PUT", "/file?path=out-dir/new.txt", b"more", )[0])
        self.assertEqual(200, self.call("POST", "/mkdir?path=out-dir/sub")[0])
        self.assertTrue(os.path.isdir(os.path.join(self.outside, "sub")))
        self.assertEqual(200, self.call("DELETE", "/file?path=out-dir/new.txt")[0])
        self.assertFalse(os.path.exists(os.path.join(self.outside, "new.txt")))

    def test_recursive_delete_never_follows_a_link(self):
        self.call("PUT", "/file?path=rwtree/keep/x.txt", b"x")
        os.symlink(self.outside, os.path.join(self.ws, "rwtree/keep/out"))
        self.assertEqual(200, self.call("DELETE", "/file?path=rwtree")[0])
        self.assertFalse(os.path.exists(os.path.join(self.ws, "rwtree")))
        self.assertEqual("SECRET", self.secret())

    def test_a_path_leaving_the_workspace_lexically_is_still_refused(self):
        self.assertEqual(400, self.call("GET", "/file?path=../etc/passwd")[0])


if __name__ == "__main__":
    unittest.main()


class SelfTest(unittest.TestCase):
    def test_selftest_passes(self):
        r = subprocess.run([sys.executable, str(AGENT), "--selftest"], capture_output=True, timeout=60)
        self.assertEqual(0, r.returncode, r.stderr.decode())

    def test_token_and_key_are_not_world_readable(self):
        with tempfile.TemporaryDirectory() as state, tempfile.TemporaryDirectory() as ws:
            port = free_port()
            env = dict(os.environ, JLLM_STATE_DIR=state, JLLM_PORT=str(port), JLLM_BIND="127.0.0.1",
                       JLLM_WORKSPACE=ws, JLLM_TLS="generate")
            proc = subprocess.Popen([sys.executable, str(AGENT)], env=env, stderr=subprocess.DEVNULL)
            try:
                for _ in range(100):
                    if (Path(state) / "token").exists() or proc.poll() is not None:
                        break
                    time.sleep(0.1)
                if proc.poll() is not None:  # no openssl here
                    self.skipTest("the daemon did not start (openssl missing?)")
                if os.name == "posix":
                    for name in ("token", "key.pem"):
                        self.assertEqual(0o600, (Path(state) / name).stat().st_mode & 0o777, name)
                self.assertTrue((Path(state) / "cert.pem").exists())
            finally:
                proc.kill()
                proc.wait()

    def test_rotate_cert_serves_a_new_certificate_to_new_connections(self):
        import http.client
        import ssl
        with tempfile.TemporaryDirectory() as state, tempfile.TemporaryDirectory() as ws:
            port = free_port()
            env = dict(os.environ, JLLM_STATE_DIR=state, JLLM_PORT=str(port), JLLM_BIND="127.0.0.1",
                       JLLM_WORKSPACE=ws, JLLM_TLS="generate")
            proc = subprocess.Popen([sys.executable, str(AGENT)], env=env, stderr=subprocess.DEVNULL)
            try:
                for _ in range(100):
                    if (Path(state) / "token").exists() or proc.poll() is not None:
                        break
                    time.sleep(0.1)
                if proc.poll() is not None:
                    self.skipTest("the daemon did not start (openssl missing?)")
                token = (Path(state) / "token").read_text()
                before = ssl.get_server_certificate(("127.0.0.1", port))
                ctx = ssl.create_default_context()
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
                c = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=20)
                c.request("POST", "/rotate-cert", headers={"X-Jllm-Token": token})
                self.assertEqual(200, c.getresponse().status)
                after = ssl.get_server_certificate(("127.0.0.1", port))
                self.assertNotEqual(before, after)
                self.assertEqual(after.strip(), (Path(state) / "cert.pem").read_text().strip())
            finally:
                proc.kill()
                proc.wait()

    def test_files_mode_reloads_the_replaced_certificate_and_reports_expiry(self):
        import http.client
        import shutil
        import ssl
        if not shutil.which("openssl"):
            self.skipTest("openssl missing")
        with tempfile.TemporaryDirectory() as state, tempfile.TemporaryDirectory() as ws, \
                tempfile.TemporaryDirectory() as certs:
            cert, key = os.path.join(certs, "c.pem"), os.path.join(certs, "k.pem")

            def make(days):
                subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                                "-nodes", "-keyout", key, "-out", cert, "-days", str(days), "-subj", "/CN=op"],
                               check=True, capture_output=True)

            make(5)
            port = free_port()
            env = dict(os.environ, JLLM_STATE_DIR=state, JLLM_PORT=str(port), JLLM_BIND="127.0.0.1", JLLM_WORKSPACE=ws,
                       JLLM_TLS="files", JLLM_TLS_CERT=cert, JLLM_TLS_KEY=key)
            proc = subprocess.Popen([sys.executable, str(AGENT)], env=env, stderr=subprocess.DEVNULL)
            try:
                for _ in range(100):
                    if (Path(state) / "token").exists() or proc.poll() is not None:
                        break
                    time.sleep(0.1)
                self.assertIsNone(proc.poll())
                token = (Path(state) / "token").read_text()
                ctx = ssl.create_default_context()
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE

                def call(method, path):
                    c = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=20)
                    c.request(method, path, headers={"X-Jllm-Token": token})
                    r = c.getresponse()
                    return r.status, json.loads(r.read() or b"{}")

                import datetime
                status, body = call("GET", "/health")
                self.assertEqual(200, status)
                left = datetime.datetime.strptime(body["certNotAfter"], "%Y-%m-%dT%H:%M:%SZ").replace(
                    tzinfo=datetime.timezone.utc) - datetime.datetime.now(datetime.timezone.utc)
                self.assertTrue(datetime.timedelta(days=4) < left <= datetime.timedelta(days=5, minutes=1), left)
                before = ssl.get_server_certificate(("127.0.0.1", port))
                make(300)
                self.assertEqual(before, ssl.get_server_certificate(("127.0.0.1", port)))  # not reloaded by itself
                self.assertEqual(200, call("POST", "/rotate-cert")[0])
                self.assertNotEqual(before, ssl.get_server_certificate(("127.0.0.1", port)))
                self.assertEqual(Path(cert).read_text().strip(), ssl.get_server_certificate(("127.0.0.1", port)).strip())
                body = call("GET", "/health")[1]
                self.assertGreater(datetime.datetime.strptime(body["certNotAfter"], "%Y-%m-%dT%H:%M:%SZ"),
                                   datetime.datetime.utcnow() + datetime.timedelta(days=200))
                Path(cert).write_text("garbage")  # a failed reload keeps the served certificate
                self.assertEqual(500, call("POST", "/rotate-cert")[0])
                self.assertEqual(200, call("GET", "/health")[0])
            finally:
                proc.kill()
                proc.wait()

    def test_plain_is_never_served_when_tls_requested_without_files(self):
        with tempfile.TemporaryDirectory() as state:
            env = dict(os.environ, JLLM_STATE_DIR=state, JLLM_PORT=str(free_port()), JLLM_BIND="127.0.0.1",
                       JLLM_TLS="files", JLLM_TLS_CERT="/no/such.pem", JLLM_TLS_KEY="/no/such.key")
            r = subprocess.run([sys.executable, str(AGENT)], env=env, capture_output=True, timeout=30)
            self.assertNotEqual(0, r.returncode)
