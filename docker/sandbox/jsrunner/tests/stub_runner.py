"""Stub runner for the launcher tests: the behaviour is chosen by the `code` field of the start message."""
import json
import os
import subprocess
import sys
import time

first = sys.stdin.readline()
start = json.loads(first)
run, token = start["run"], start["token"]
mode = start["code"]


def msg(kind, **kw):
    d = {"v": 1, "type": kind, "run": run, "token": token}
    d.update(kw)
    return d


def send(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def done(**kw):
    base = dict(ok=True, console="", consoleTruncated=False, calls=0, cpuMs=1, wallMs=1)
    base.update(kw)
    send(msg("done", **base))


if mode == "echo":
    done(value='"ok"', console="hi\n")
elif mode == "hang":
    send(msg("heartbeat", seq=1, state="running"))
    while True:
        time.sleep(1)
elif mode == "wait":  # a tool-call round trip: call n=1, answer with the value of result 1
    send(msg("call", n=1, tool="read_file", args={"path": "a"}))
    for line in sys.stdin:
        m = json.loads(line)
        if m.get("type") == "result" and m.get("n") == 1:
            done(value=json.dumps(m.get("value")))
            break
elif mode == "eof":  # exits without done when the channel closes
    send(msg("heartbeat", seq=1, state="running"))
    for line in sys.stdin:
        pass
    sys.exit(0)
elif mode == "flood":  # one line above messageBytes
    sys.stdout.write("x" * 6000 + "\n")
    sys.stdout.flush()
    time.sleep(30)
elif mode == "bigconsole":
    done(console="a" * 1000, consoleTruncated=False)
elif mode == "bigvalue":
    done(value=json.dumps("v" * 1000))
elif mode == "exit3":
    sys.exit(3)
elif mode == "stderr":
    sys.stderr.write("e" * 100000)
    sys.stderr.flush()
    done(value="1")
elif mode == "afterdone":  # a runner line after done must not reach the server
    done(value="1")
    send(msg("heartbeat", seq=99, state="running"))
elif mode == "limits":
    info = {"argv": sys.argv[1:], "cwd": os.getcwd(), "env": sorted(os.environ.keys()),
            "home": os.environ.get("HOME"), "tmpdir": os.environ.get("TMPDIR")}
    try:
        import resource
        info["rlimit"] = {n: resource.getrlimit(getattr(resource, n))
                          for n in ("RLIMIT_AS", "RLIMIT_NPROC", "RLIMIT_CPU", "RLIMIT_FSIZE", "RLIMIT_CORE")}
        info["sid"] = os.getsid(0)
        info["pid"] = os.getpid()
    except ImportError:
        pass
    done(console=json.dumps(info))
elif mode == "spawn":  # a grandchild that must die with the group
    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
    send(msg("heartbeat", seq=1, state="running", pid=child.pid))
    while True:
        time.sleep(1)
else:
    sys.exit(9)
