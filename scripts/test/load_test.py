#!/usr/bin/env python3
"""TEST ONLY: E32 minimal load test of the jllm-web stack (Caddy -> jllm-web -> LiteLLM -> FAKE upstream).

N users each start R chat runs while S extra SSE connections are held open through the proxy; reports run latency
(start to run_finished), errors and the SSE connections that stayed up. The upstream is the deterministic fake model, so the
numbers measure jllm-web, the proxy and LiteLLM overhead, never a real provider. By default the server runs ONE chat run at
a time per node (execution.maxParallel = 1): run latency then includes the queue wait, which is what a user sees.

  scripts/test/load_test.py [--users 8] [--runs 2] [--sse 30] [--hold 20] [--keep] [--skip-build]
"""
import argparse
import concurrent.futures as cf
import os
import statistics
import sys
import threading
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stack as S  # noqa: E402
from litellm_smoke import ensure_build  # noqa: E402

PW = "Load-pw-12345!"


def pct(v, p):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * p))] if v else float("nan")


def user_job(uid, runs, timeout):
    api = S.Api()
    api.login(uid, PW)
    out = []
    for i in range(runs):
        t0 = time.time()
        try:
            ev, st = api.run(f"load {uid} {i}", timeout=timeout)
            ok = st < 300 and "FAKE-REPLY" in S.reply_text(ev) and not S.errors(ev)
            out.append((ok, time.time() - t0, "; ".join(S.errors(ev)) or (f"start {st}" if st >= 300 else "")))
        except Exception as e:  # noqa: BLE001 - a load test records every failure
            out.append((False, time.time() - t0, repr(e)))
    return out


def sse_hold(api, chat, hold, stop, res):
    """Opens the chat's event stream and counts it alive when it is still readable after `hold` seconds."""
    try:
        req = urllib.request.Request(f"{api.base}/api/chat/{chat}/events", headers={"Accept": "text/event-stream"})
        with api.opener.open(req, timeout=hold + 30) as r:
            res["opened"] += 1
            deadline = time.time() + hold
            while time.time() < deadline and not stop.is_set():
                if not r.readline():   # heartbeats keep it moving; a closed stream returns b""
                    res["closed"] += 1
                    break
    except Exception:  # noqa: BLE001
        res["failed"] += 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--users", type=int, default=8)
    ap.add_argument("--runs", type=int, default=2)
    ap.add_argument("--sse", type=int, default=30)
    ap.add_argument("--hold", type=int, default=20)
    ap.add_argument("--run-timeout", type=int, default=300)
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--skip-build", action="store_true")
    a = ap.parse_args()
    ensure_build(a.skip_build)
    stk = S.Stack()
    rc = 0
    try:
        stk.up()
        stk.wait_litellm()
        admin = S.Api()
        admin.login("admin", stk.admin_password())
        assert admin.call("PUT", "/api/admin/providers/litellm", {"type": "litellm", "baseUrl": "http://litellm:4000/v1", "model": "fake-gpt",
                                                                  "userAuth": "token", "provisioned": True})[0] == 200
        assert admin.call("PUT", "/api/admin/providers/_default", {"name": "litellm"})[0] == 200
        assert admin.call("POST", "/api/admin/roles", {"name": "load", "tools": ["run_js"], "approval": "off", "readOnly": True})[0] in (200, 201)
        assert admin.call("PUT", "/api/admin/roles/load/settings/litellm", {"max_budget": 1000})[0] == 200
        users = [f"load{i}" for i in range(a.users)]
        for u in users:
            s, b = admin.call("POST", "/api/admin/users", {"id": u, "name": u, "role": "load", "password": PW})
            assert s in (200, 201), (s, b)
        t = time.time()
        while time.time() - t < 60 and any(stk.litellm_key(u) is None for u in users):
            time.sleep(1)

        # SSE connections: one idle chat of the first user, S subscribers held for --hold seconds
        holder = S.Api()
        holder.login(users[0], PW)
        chat = holder.new_chat()
        sse = {"opened": 0, "alive": 0, "failed": 0, "closed": 0}
        stop = threading.Event()
        sse_threads = [threading.Thread(target=sse_hold, args=(holder, chat, a.hold + a.users * a.runs * 3, stop, sse), daemon=True)
                       for _ in range(a.sse)]
        for th in sse_threads:
            th.start()
        time.sleep(3)

        t0 = time.time()
        with cf.ThreadPoolExecutor(max_workers=a.users) as ex:
            futs = [ex.submit(user_job, u, a.runs, a.run_timeout) for u in users]
            runs = [r for f in futs for r in f.result()]
        wall = time.time() - t0
        time.sleep(max(0, a.hold - wall))
        stop.set()
        alive_now = sum(1 for th in sse_threads if th.is_alive())
        sse["alive"] = alive_now
        lat = [d for ok, d, _ in runs if ok]
        bad = [(d, m) for ok, d, m in runs if not ok]
        print(f"upstream: FAKE model; stack: caddy -> jllm-web -> litellm -> fake (one run at a time per node by default)")
        print(f"runs: {len(runs)} ({a.users} users x {a.runs}), ok {len(lat)}, errors {len(bad)}, wall {wall:.1f}s, "
              f"throughput {len(runs) / wall:.2f} runs/s")
        if lat:
            print(f"run latency s: p50 {statistics.median(lat):.2f}  p95 {pct(lat, .95):.2f}  max {max(lat):.2f}")
        for d, m in bad[:10]:
            print(f"  error after {d:.1f}s: {m[:200]}")
        print(f"SSE: requested {a.sse}, opened {sse['opened']}, still streaming at the end {sse['alive']}, closed early {sse['closed']}, failed {sse['failed']}")
        rc = 0 if not bad and sse["failed"] == 0 and sse["closed"] == 0 else 1
    finally:
        if a.keep:
            print("stack left running (project jllm-smoke)")
        else:
            stk.down()
    sys.exit(rc)


if __name__ == "__main__":
    main()
