"""Protocol-level tests of the jsrun launcher and jskill, driven with a stub runner.

They need neither Docker nor native-image: only Python 3. The relay, caps and timers run on every OS; process groups,
rlimits and jskill are POSIX features and are skipped elsewhere. Run: python -m unittest discover -s docker/sandbox/jsrunner/tests
"""
import json
import os
import queue
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
JSRUN = os.path.join(HERE, "..", "jsrun")
JSKILL = os.path.join(HERE, "..", "jskill")
STUB = os.path.join(HERE, "stub_runner.py")
TOKEN = "q8Zp0n2m5G1b0kTn3wHcX9gJd4uVwLr7YzA1sEoBfhU"
POSIX = os.name == "posix"
posix_only = unittest.skipUnless(POSIX, "process groups and jskill exist only on POSIX systems")
linux_only = unittest.skipUnless(sys.platform.startswith("linux"),
                                 "the launcher enforces rlimits (address space, processes) only on Linux")


def alive(pid):
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


class Run:
    """One jsrun process, talked to like the server does."""

    def __init__(self, base, extra_env=None, script=JSRUN):
        env = dict(os.environ)
        env["JSRUN_BASE"] = base
        env["JSRUN_RUNNER"] = json.dumps([sys.executable, STUB])
        env.update(extra_env or {})
        self.proc = subprocess.Popen([sys.executable, script], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.PIPE, env=env)
        self.lines = queue.Queue()
        self.err = bytearray()
        threading.Thread(target=self._read_out, daemon=True).start()
        threading.Thread(target=self._read_err, daemon=True).start()

    def _read_out(self):
        for raw in self.proc.stdout:
            self.lines.put(json.loads(raw))
        self.lines.put(None)

    def _read_err(self):
        self.err.extend(self.proc.stderr.read())

    def send(self, obj):
        self.proc.stdin.write((json.dumps(obj) + "\n").encode())
        self.proc.stdin.flush()

    def start(self, run, code, **limits):
        self.send({"v": 1, "type": "start", "run": run, "token": TOKEN, "chat": "c", "code": code,
                   "limits": limits, "tools": []})

    def recv(self, timeout=15):
        try:
            return self.lines.get(timeout=timeout)
        except queue.Empty:
            raise AssertionError("no message from jsrun in %s s" % timeout)

    def until(self, kind, timeout=15):
        end = time.time() + timeout
        while True:
            m = self.recv(max(0.1, end - time.time()))
            if m is None or m.get("type") == kind:
                return m

    def all(self, timeout=15):
        out = []
        while True:
            m = self.recv(timeout)
            if m is None:
                return out
            out.append(m)

    def wait(self, timeout=15):
        return self.proc.wait(timeout)

    def close(self):
        try:
            self.proc.stdin.close()
        except OSError:
            pass
        if self.proc.poll() is None:
            self.proc.kill()
        self.proc.wait()


class LauncherTest(unittest.TestCase):
    def setUp(self):
        self.base = tempfile.mkdtemp(prefix="jsrun-test-")
        self.runs = []

    def tearDown(self):
        for r in self.runs:
            r.close()
        shutil.rmtree(self.base, ignore_errors=True)

    def new(self, **env):
        r = Run(self.base, env)
        self.runs.append(r)
        return r

    # ---------------------------------------------------------------------------------------------- relay

    def test_start_and_done_are_relayed_and_the_run_dir_is_removed(self):
        r = self.new()
        r.start("run-echo-1", "echo")
        done = r.until("done")
        self.assertTrue(done["ok"])
        self.assertEqual('"ok"', done["value"])
        self.assertEqual("hi\n", done["console"])
        self.assertEqual("run-echo-1", done["run"])
        self.assertEqual(0, r.wait())
        self.assertEqual([], os.listdir(self.base))

    def test_tool_call_round_trip_is_relayed_both_ways(self):
        r = self.new()
        r.start("run-wait-1", "wait")
        call = r.until("call")
        self.assertEqual(1, call["n"])
        r.send({"v": 1, "type": "result", "run": "run-wait-1", "token": TOKEN, "n": 1, "ok": True, "value": "hello"})
        done = r.until("done")
        self.assertEqual('"hello"', done["value"])

    def test_unsupported_version_is_refused_without_starting_a_runner(self):
        r = self.new()
        r.send({"v": 2, "type": "start", "run": "run-v2-0001", "token": TOKEN, "code": "echo"})
        m = r.recv()
        self.assertEqual("error", m["type"])
        self.assertEqual("unsupported_version", m["code"])
        self.assertEqual([1], m["supported"])
        self.assertEqual(2, r.wait())
        self.assertEqual([], os.listdir(self.base))

    def test_bad_run_id_or_token_is_a_protocol_error(self):
        for run, token in (("short", TOKEN), ("run/../../x1", TOKEN), ("run-badtok-1", "tooshort")):
            r = self.new()
            r.send({"v": 1, "type": "start", "run": run, "token": token, "code": "echo"})
            m = r.recv()
            self.assertEqual("protocol", m["code"], run)
            self.assertEqual(2, r.wait())
        self.assertEqual([], os.listdir(self.base))

    def test_a_run_id_is_never_reused_while_its_directory_exists(self):
        first = self.new()
        first.start("run-dup-0001", "hang")
        first.until("heartbeat")
        second = self.new()
        second.start("run-dup-0001", "echo")
        m = second.recv()
        self.assertEqual("error", m["type"])
        self.assertEqual(2, second.wait())

    def test_concurrent_run_cap_answers_busy(self):
        first = self.new(JSRUN_MAX_RUNS="1")
        first.start("run-busy-001", "hang")
        first.until("heartbeat")
        second = self.new(JSRUN_MAX_RUNS="1")
        second.start("run-busy-002", "echo")
        self.assertEqual("busy", second.recv()["code"])

    def test_runner_that_exits_without_done_is_reported_as_internal_error(self):
        r = self.new()
        r.start("run-exit-001", "exit3")
        m = r.until("error")
        self.assertEqual("internal", m["code"])
        self.assertIn("code 3", m["message"])
        self.assertNotEqual(0, r.wait())

    def test_nothing_is_relayed_after_done(self):
        r = self.new()
        r.start("run-after-001", "afterdone")
        types = [m["type"] for m in r.all()]
        self.assertEqual(["done"], types)

    # ------------------------------------------------------------------------------------------------ caps

    def test_console_above_the_cap_is_truncated_by_the_launcher(self):
        r = self.new()
        r.start("run-cons-0001", "bigconsole", consoleBytes=100)
        done = r.until("done")
        self.assertEqual(100, len(done["console"]))
        self.assertTrue(done["consoleTruncated"])

    def test_result_above_the_cap_becomes_a_failure(self):
        r = self.new()
        r.start("run-bigv-0001", "bigvalue", resultBytes=100)
        done = r.until("done")
        self.assertFalse(done["ok"])
        self.assertEqual("result_too_large", done["code"])
        self.assertNotIn("value", done)

    def test_runner_line_above_message_bytes_ends_the_run(self):
        r = self.new()
        r.start("run-flood-001", "flood", messageBytes=4096)
        m = r.until("error")
        self.assertEqual("too_large", m["code"])
        self.assertNotEqual(0, r.wait())

    def test_server_line_above_message_bytes_ends_the_run(self):
        r = self.new()
        r.start("run-big-in-01", "hang", messageBytes=4096)
        r.until("heartbeat")
        r.proc.stdin.write(b"x" * 6000 + b"\n")
        r.proc.stdin.flush()
        self.assertEqual("too_large", r.until("error")["code"])
        self.assertNotEqual(0, r.wait())

    def test_stderr_is_capped_and_the_run_still_completes(self):
        r = self.new()
        r.start("run-stderr-01", "stderr")
        self.assertTrue(r.until("done")["ok"])
        self.assertEqual(0, r.wait())
        time.sleep(0.2)
        self.assertLessEqual(len(r.err), 16 * 1024)

    # ----------------------------------------------------------------------------------------- dead-man timer

    def test_silence_from_the_server_kills_the_run(self):
        r = self.new()
        r.start("run-silent-01", "hang", silenceMs=1000)
        m = r.until("error", timeout=20)
        self.assertEqual("silence", m["code"])
        self.assertNotEqual(0, r.wait())
        self.assertEqual([], os.listdir(self.base))

    def test_server_heartbeats_keep_a_run_alive_beyond_the_silence_time(self):
        r = self.new()
        r.start("run-beat-0001", "wait", silenceMs=1000)
        r.until("call")
        end = time.time() + 4.5  # longer than silenceMs plus the launcher's slack
        while time.time() < end:
            r.send({"v": 1, "type": "heartbeat", "run": "run-beat-0001", "token": TOKEN, "seq": 1, "state": "waiting_tool"})
            time.sleep(0.4)
        self.assertIsNone(r.proc.poll())
        r.send({"v": 1, "type": "result", "run": "run-beat-0001", "token": TOKEN, "n": 1, "ok": True, "value": "late"})
        self.assertEqual('"late"', r.until("done")["value"])

    def test_closing_stdin_kills_the_runner_and_ends_the_launcher(self):
        r = self.new()
        r.start("run-eof-00001", "hang")
        r.until("heartbeat")
        r.proc.stdin.close()
        started = time.time()
        self.assertNotEqual(0, r.wait(15))
        self.assertLess(time.time() - started, 10)
        self.assertEqual([], os.listdir(self.base))

    def test_kill_without_grace_stops_a_runner_that_ignores_it(self):
        r = self.new()
        r.start("run-kill-0001", "hang")
        r.until("heartbeat")
        r.send({"v": 1, "type": "kill", "run": "run-kill-0001", "token": TOKEN, "reason": "timeout", "graceMs": 0})
        self.assertNotEqual(0, r.wait(10))
        self.assertEqual([], os.listdir(self.base))

    def test_kill_with_grace_stops_a_runner_that_ignores_it_after_the_grace_period(self):
        r = self.new()
        r.start("run-grace-001", "hang")
        r.until("heartbeat")
        r.send({"v": 1, "type": "kill", "run": "run-grace-001", "token": TOKEN, "reason": "cancel", "graceMs": 500})
        started = time.time()
        self.assertNotEqual(0, r.wait(10))
        self.assertGreaterEqual(time.time() - started, 0.4)

    # ---------------------------------------------------------------------------------- POSIX: limits, groups

    @linux_only
    def test_runner_gets_rlimits_its_own_session_a_private_dir_and_a_minimal_environment(self):
        r = self.new(JSRUN_PIDS="123", JSRUN_CPU_MARGIN="7", JSRUN_AS_MARGIN=str(1024 * 1024 * 1024))
        heap = 64 * 1024 * 1024
        r.start("run-limits-01", "limits", heapBytes=heap, timeoutMs=20000)
        info = json.loads(r.until("done")["console"])
        run_dir = os.path.join(self.base, "run-limits-01")
        self.assertEqual(os.path.realpath(run_dir), os.path.realpath(info["cwd"]))
        self.assertEqual(run_dir, info["home"])
        self.assertEqual(run_dir, info["tmpdir"])
        self.assertEqual(["-Xmx%d" % heap], info["argv"])
        self.assertEqual(["HOME", "LANG", "TMPDIR"], [k for k in info["env"] if k in ("HOME", "LANG", "TMPDIR")])
        self.assertNotIn("JSRUN_BASE", info["env"])
        rl = info["rlimit"]
        want_as = 2 * heap + 1024 * 1024 * 1024
        self.assertEqual([want_as, want_as], rl["RLIMIT_AS"])
        self.assertEqual([123, 123], rl["RLIMIT_NPROC"])
        self.assertEqual([27, 29], rl["RLIMIT_CPU"])  # 20 s + 7 s margin, hard limit 2 s later
        self.assertEqual([1024 * 1024, 1024 * 1024], rl["RLIMIT_FSIZE"])
        self.assertEqual([0, 0], rl["RLIMIT_CORE"])
        self.assertEqual(info["pid"], info["sid"])  # session leader, so the pid is the process group id

    @posix_only
    def test_the_whole_process_group_dies_with_the_run(self):
        r = self.new()
        r.start("run-group-001", "spawn")
        pid = r.until("heartbeat")["pid"]
        self.assertTrue(alive(pid))
        r.proc.stdin.close()
        r.wait(15)
        deadline = time.time() + 5
        while alive(pid) and time.time() < deadline:
            time.sleep(0.1)
        self.assertFalse(alive(pid), "the grandchild survived the run")

    @posix_only
    def test_jskill_kills_the_run_group_and_reports_unknown_runs(self):
        env = dict(os.environ, JSRUN_BASE=self.base)
        r = self.new()
        r.start("run-jskill-01", "spawn")
        pid = r.until("heartbeat")["pid"]
        done = subprocess.run([sys.executable, JSKILL, "run-jskill-01"], env=env, capture_output=True)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertNotEqual(0, r.wait(15))
        deadline = time.time() + 5
        while alive(pid) and time.time() < deadline:
            time.sleep(0.1)
        self.assertFalse(alive(pid))
        unknown = subprocess.run([sys.executable, JSKILL, "run-nothere-1"], env=env, capture_output=True)
        self.assertEqual(3, unknown.returncode)
        bad = subprocess.run([sys.executable, JSKILL, "../etc"], env=env, capture_output=True)
        self.assertEqual(2, bad.returncode)

    @posix_only
    def test_a_base_directory_not_private_to_the_user_is_refused(self):
        os.chmod(self.base, 0o755)
        r = self.new()
        r.start("run-perm-0001", "echo")
        m = r.recv()
        self.assertEqual("internal", m["code"])
        self.assertEqual(2, r.wait())


if __name__ == "__main__":
    unittest.main()
