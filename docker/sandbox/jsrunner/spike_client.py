#!/usr/bin/env python3
"""Measurement client of the feasibility spike: drives jsrun through `docker exec -i` like the server engine does.

usage: spike_client.py CONTAINER cold|cpu|latency [N]
  cold     N runs of `return 1`: time from starting the exec to the done message (process + engine cold start)
  cpu      N runs of bench.js: wall time as seen by the client, and cpuMs/wallMs reported by the runner
  latency  one run with N tool calls answered immediately: client-side round trip per call (call seen -> next call seen)
Prints one JSON object. Stdlib only; works on Linux, macOS and Windows hosts with a docker CLI.
"""
import json
import os
import secrets
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))


def start_message(run, code, limits=None):
    return {"v": 1, "type": "start", "run": run, "token": secrets.token_urlsafe(32), "chat": "spike", "code": code,
            "limits": limits or {}, "tools": [{"name": "echo", "description": "Echoes", "group": "Spike",
                                               "kind": "READ_ONLY", "schema": {"type": "object"}}]}


def exec_run(container, start, on_call=None):
    """Runs one script; returns (done message, seconds from spawn to done, list of call arrival times)."""
    t0 = time.perf_counter()
    p = subprocess.Popen(["docker", "exec", "-i", "-u", "jsrunner", container, "/opt/jllm/jsrunner/jsrun"],
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    p.stdin.write((json.dumps(start) + "\n").encode())
    p.stdin.flush()
    arrivals = []
    done = None
    for raw in p.stdout:
        m = json.loads(raw)
        if m["type"] == "call":
            arrivals.append(time.perf_counter())
            reply = {"v": 1, "type": "result", "run": start["run"], "token": start["token"], "n": m["n"],
                     "ok": True, "value": "ok"}
            p.stdin.write((json.dumps(reply) + "\n").encode())
            p.stdin.flush()
        elif m["type"] == "done":
            done = m
            break
        elif m["type"] == "error":
            done = m
            break
    elapsed = time.perf_counter() - t0
    try:
        p.stdin.close()
    except OSError:
        pass
    p.wait(timeout=30)
    return done, elapsed, arrivals


def summary(values):
    values = sorted(values)
    return {"n": len(values), "min": values[0], "median": statistics.median(values), "max": values[-1],
            "p95": values[min(len(values) - 1, int(len(values) * 0.95))]}


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 2
    container, mode = argv[1], argv[2]
    n = int(argv[3]) if len(argv) > 3 else (200 if mode == "latency" else 20)
    out = {"mode": mode}
    if mode == "cold":
        times = []
        for i in range(n):
            done, el, _ = exec_run(container, start_message("cold-%08d" % i, "return 1"))
            assert done and done.get("ok"), done
            times.append(el * 1000)
        out["clientMs"] = summary(times)
    elif mode == "cpu":
        code = open(os.path.join(HERE, "bench.js")).read()
        wall, cpu, run_wall = [], [], []
        for i in range(n):
            done, el, _ = exec_run(container, start_message("cpu-%09d" % i, code,
                                                           {"timeoutMs": 300000, "statementLimit": 10 ** 12}))
            assert done and done.get("ok"), done
            wall.append(el * 1000)
            cpu.append(done["cpuMs"])
            run_wall.append(done["wallMs"])
        out["clientMs"] = summary(wall)
        out["runnerCpuMs"] = summary(cpu)
        out["runnerWallMs"] = summary(run_wall)
    elif mode == "latency":
        code = "for (let i = 0; i < %d; i++) tools.echo({i: i}); return 1;" % n
        done, el, arrivals = exec_run(container, start_message("lat-00000001", code, {"maxCalls": n + 10}))
        assert done and done.get("ok"), done
        gaps = [(b - a) * 1000 for a, b in zip(arrivals, arrivals[1:])]
        out["calls"] = len(arrivals)
        out["roundTripMs"] = summary(gaps)
    else:
        print(__doc__)
        return 2
    print(json.dumps(out))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
