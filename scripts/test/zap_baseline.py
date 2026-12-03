#!/usr/bin/env python3
"""TEST ONLY: E28 automated half. OWASP ZAP baseline (passive scan + spider, unauthenticated) against the jllm-web stack
behind the Caddy proxy. Not a penetration test: no login, no active attack. Reports go to --out (default ./zap-report).

  scripts/test/zap_baseline.py [--out DIR] [--keep] [--skip-build] [--image ghcr.io/zaproxy/zaproxy:stable]

ZAP runs in the network namespace of the proxy container, so it reaches the site as https://localhost (Caddy's internal CA
is not trusted by ZAP: it is told to ignore certificate errors, tests only). Exit code: 0 no FAIL-level alert, 1 otherwise.
"""
import argparse
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stack as S  # noqa: E402
from litellm_smoke import ensure_build  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(os.getcwd(), "zap-report"))
    ap.add_argument("--image", default="ghcr.io/zaproxy/zaproxy:stable")
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--skip-build", action="store_true")
    a = ap.parse_args()
    ensure_build(a.skip_build)
    os.makedirs(a.out, exist_ok=True)
    os.chmod(a.out, 0o777)   # the zap user in the container writes here
    stk = S.Stack()
    rc = 1
    try:
        stk.up()
        stk.wait_litellm()
        admin = S.Api()
        admin.login("admin", stk.admin_password())   # also proves the site is up before the scan
        cid = stk.compose("ps", "-q", "proxy", capture=True).stdout.strip()
        cmd = ["docker", "run", "--rm", "--network", f"container:{cid}", "-v", f"{os.path.abspath(a.out)}:/zap/wrk:rw",
               a.image, "zap-baseline.py", "-t", "https://localhost", "-r", "zap.html", "-J", "zap.json", "-w", "zap.md",
               "-I", "-z", "-config connection.ssl.skipCertificateCheck=true"]
        rc = subprocess.run(cmd).returncode
        print(f"zap exit {rc} (0 clean, 1 failures, 2 warnings only); reports in {a.out}")
    finally:
        if not a.keep:
            stk.down()
    sys.exit(0 if rc in (0, 2) else 1)


if __name__ == "__main__":
    main()
