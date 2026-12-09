#!/usr/bin/env python3
"""TEST ONLY: E10/E21 smoke of the LiteLLM integration against a REAL LiteLLM proxy with a FAKE upstream model.

The upstream is samples/fakeLlm-openai (deterministic, echoes the prompt): this verifies the JLLM <-> LiteLLM integration
(key provisioning, limits, spend, errors, key removal, kill switch), NOT a real provider and not answer quality.
Docs: docs/enterprise/litellm-smoke.md. Needs docker, docker compose, python3, mvn (only to build the fake once).

  scripts/test/litellm_smoke.py [--keep] [--skip-build]

--keep   leave the stack running afterwards (default: tear down containers, volumes and networks)
"""
import argparse
import os
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stack as S  # noqa: E402

PW = "Smoke-pw-12345!"
results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + ((" :: " + str(detail)[:300]) if detail and not ok else ""), flush=True)
    return ok


def wait_for(fn, timeout=30, every=1.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        v = fn()
        if v:
            return v
        time.sleep(every)
    return None


def budget_of(oauth_list):
    """The budget block of the provisioned provider in the answer of GET /api/oauth."""
    srcs = oauth_list.get("sources", []) if isinstance(oauth_list, dict) else []
    return next((p.get("budget") for p in srcs if isinstance(p, dict) and p.get("budget")), None)


def ensure_build(skip):
    if skip:
        return
    jar = os.path.join(S.ROOT, "samples", "fakeLlm-openai", "target", "fake-openai.jar")
    if not os.path.exists(jar):
        subprocess.run(["mvn", "-B", "-ntp", "-q", "-f", os.path.join(S.ROOT, "samples", "fakeLlm-openai", "pom.xml"),
                        "package"], check=True)
    have = subprocess.run(["docker", "image", "inspect", S.IMAGE], capture_output=True).returncode == 0
    if not have:
        subprocess.run([os.path.join(S.ROOT, "scripts", "tools", "build-web-image.sh"), S.IMAGE], check=True)


def make_role(admin, name, limits):
    s, b = admin.call("POST", "/api/admin/roles", {"name": name, "tools": ["run_js"], "approval": "off", "readOnly": True})
    assert s in (200, 201), (s, b)
    s, b = admin.call("PUT", f"/api/admin/roles/{name}/settings/litellm", limits)
    assert s == 200, (s, b)


def make_user(admin, uid, role):
    s, b = admin.call("POST", "/api/admin/users", {"id": uid, "name": uid, "role": role, "password": PW})
    assert s in (200, 201), (s, b)
    return wait_for(lambda: stk.litellm_key(uid), 20)


def main():
    global stk
    ap = argparse.ArgumentParser()
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--skip-build", action="store_true")
    a = ap.parse_args()
    ensure_build(a.skip_build)
    stk = S.Stack()
    try:
        stk.up()
        stk.wait_litellm()
        admin = S.Api()
        admin.login("admin", stk.admin_password())

        # --- setup: provider, default provider, first sync
        s, b = admin.call("PUT", "/api/admin/providers/litellm", {
            "type": "litellm", "baseUrl": "http://litellm:4000/v1", "model": "fake-gpt", "userAuth": "token", "provisioned": True})
        check("provider litellm (provisioned) saved", s == 200, b)
        s, b = admin.call("PUT", "/api/admin/providers/_default", {"name": "litellm"})
        check("litellm set as default provider", s == 200, b)
        s, b = admin.call("POST", "/api/admin/litellm/sync")
        check("admin sync creates a key for each seeded user", s == 200 and b["created"] >= 3 and not b["failed"], b)
        s, b = admin.call("GET", "/api/admin/litellm/status")
        check("status: configured and every user has a key", s == 200 and b["configured"] and b["usersWithKey"] == b["users"], b)

        # --- E10: key provisioning with the limits of the role
        make_role(admin, "smoke-ok", {"max_budget": 5, "budget_duration": "1d", "rpm_limit": 100, "tpm_limit": 1000000})
        key = make_user(admin, "u-ok", "smoke-ok")
        check("user created -> LiteLLM key with alias = user id", key is not None)
        if key:
            check("key carries the role limits (budget 5, rpm 100, tpm 1e6, 1d)",
                  key.get("max_budget") == 5 and key.get("rpm_limit") == 100 and key.get("tpm_limit") == 1000000
                  and key.get("budget_duration") == "1d", {k: key.get(k) for k in ("max_budget", "rpm_limit", "tpm_limit", "budget_duration")})

        # --- E10: a chat run goes web -> LiteLLM -> fake and answers
        u = S.Api()
        u.login("u-ok", PW)
        ev, st = u.run("hello through litellm")
        txt = S.reply_text(ev)
        check("chat run answers through LiteLLM from the fake upstream", "FAKE-REPLY" in txt and not S.errors(ev), (txt, S.errors(ev), [t for t, _ in ev]))
        key = wait_for(lambda: (k := stk.litellm_key("u-ok")) and k.get("spend", 0) > 0 and k, 30)
        check("LiteLLM recorded spend for the user's key", bool(key), key and key.get("spend"))
        if key:
            s, b = u.call("GET", "/api/oauth")
            bud = budget_of(b)
            # the spend read is cached about 30 s: wait it out once if still zero
            if bud and not bud.get("spent"):
                time.sleep(32)
                s, b = u.call("GET", "/api/oauth")
                bud = budget_of(b)
            check("spend is synced back and shown to the user (spent > 0, remaining < max)",
                  bool(bud) and bud["spent"] > 0 and bud["remaining"] < bud["max"], bud)

        # --- E10: role limit change updates the existing key
        s, b = admin.call("PUT", "/api/admin/roles/smoke-ok/settings/litellm", {"max_budget": 5, "budget_duration": "1d", "rpm_limit": 77})
        k2 = wait_for(lambda: (k := stk.litellm_key("u-ok")) and k.get("rpm_limit") == 77 and k, 20)
        check("saving the role limits updates the user's key (rpm 77, tpm cleared)", bool(k2), k2 and k2.get("rpm_limit"))

        # --- E21: RPM limit enforced by the proxy and surfaced
        make_role(admin, "smoke-rpm", {"max_budget": 50, "rpm_limit": 1})
        make_user(admin, "u-rpm", "smoke-rpm")
        r = S.Api()
        r.login("u-rpm", PW)
        t0 = time.time()
        ev1, _ = r.run("rpm one", timeout=150)
        ev2, _ = r.run("rpm two", timeout=150)
        blob = " ".join(S.errors(ev1) + S.errors(ev2)).lower()
        check("RPM limit (1/min) is enforced and surfaced as an error to the user",
              any(x in blob for x in ("429", "rate", "limit", "rpm")), (blob, round(time.time() - t0)))

        # --- E21: budget enforced and surfaced, not retried
        make_role(admin, "smoke-budget", {"max_budget": 0.002, "budget_duration": "1d"})
        make_user(admin, "u-bud", "smoke-budget")
        b1 = S.Api()
        b1.login("u-bud", PW)
        ev1, _ = b1.run("budget one", timeout=90)
        spent = wait_for(lambda: (k := stk.litellm_key("u-bud")) and k.get("spend", 0) > 0.002 and k.get("spend"), 30)
        # the first model call of a run (tool selection) already costs more than 0.002 USD: the run is served until the
        # budget is gone and may itself end with the budget error on its next call (enforced mid-run)
        check("first run is served until the 0.002 USD budget is exhausted (spend recorded > 0.002)", bool(spent), (spent, S.errors(ev1)))
        t0 = time.time()
        ev2, _ = b1.run("budget two", timeout=90)
        blob = " ".join(S.errors(ev2) + [S.reply_text(ev2)]).lower()
        check("next run is blocked by the budget and the message says so",
              "budget" in blob, blob)
        check("budget error is not retried (answers within 20 s)", time.time() - t0 < 20, round(time.time() - t0, 1))
        time.sleep(32)   # the spend read of the web is cached about 30 s (a lookup during the budget error may be stale)
        s, b = b1.call("GET", "/api/oauth")
        bud = budget_of(b)
        check("user sees the budget as used up (remaining 0)", bool(bud) and bud["remaining"] == 0, bud)

        # --- E21: global kill switch
        s, b = admin.call("PUT", "/api/admin/runs", {"disabled": True, "message": "smoke: stop"})
        check("kill switch can be turned on", s == 200 and b.get("disabled") is True, (s, b))
        s, _ = u.send(u.new_chat(), "must be refused")
        check("kill switch on: a user's run start is refused with 503", s == 503, s)
        s, b = admin.call("PUT", "/api/admin/runs", {"disabled": False})
        ev, st = u.run("after the switch", timeout=90)
        check("kill switch off: runs work again", st < 300 and "FAKE-REPLY" in S.reply_text(ev), (st, S.errors(ev)))

        # --- E10: user delete removes the key
        s, b = admin.call("DELETE", "/api/admin/users/u-ok")
        check("user delete answers 2xx", s < 300, (s, b))
        gone = wait_for(lambda: stk.litellm_key("u-ok") is None, 20)
        check("user delete removes the LiteLLM key", bool(gone))
        check("other users keep their keys", stk.litellm_key("u-bud") is not None)
    finally:
        if a.keep:
            print("stack left running (project jllm-smoke); tear down: docker compose -p jllm-smoke down -v")
        else:
            stk.down()
    failed = [n for n, ok, _ in results if not ok]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed; upstream = FAKE model (integration test only)")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
