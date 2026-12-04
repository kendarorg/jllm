"""TEST ONLY helpers shared by the stack smoke and load scripts: compose lifecycle and a tiny jllm-web API client.

Standard library only. The stack is deploy/compose + deploy/compose/test/compose.litellm-fake.yaml (a fake OpenAI-compatible
upstream behind a real LiteLLM proxy): it verifies the integration, never a real model. See docs/enterprise/litellm-smoke.md.
"""
import http.cookiejar
import json
import os
import re
import secrets
import ssl
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
COMPOSE_DIR = os.path.join(ROOT, "deploy", "compose")
PROJECT = "jllm-smoke"
HTTPS_PORT = int(os.environ.get("SMOKE_HTTPS_PORT", "18443"))
HTTP_PORT = int(os.environ.get("SMOKE_HTTP_PORT", "18080"))
LITELLM_PORT = 14000   # published on loopback by the test override
SITE_HOST = os.environ.get("SMOKE_HOST", "localhost")   # Caddy site name (the zap script uses a dotted name: Java sends no SNI for "localhost")
BASE = f"https://localhost:{HTTPS_PORT}"
IMAGE = os.environ.get("JLLM_IMAGE", "jllm-web:smoke")

_CTX = ssl.create_default_context()
_CTX.check_hostname = False
_CTX.verify_mode = ssl.CERT_NONE   # Caddy's internal CA: tests only


class Stack:
    """Brings the test stack up and down; keeps its generated secrets in a private temp dir."""

    def __init__(self):
        self.work = tempfile.mkdtemp(prefix="jllm-smoke-")
        self.master = "sk-smoke-" + secrets.token_hex(12)
        self.env_file = os.path.join(self.work, "env")
        env = {
            "JLLM_HOST": SITE_HOST, "JLLM_PUBLIC_URL": f"https://{SITE_HOST}:{HTTPS_PORT}", "JLLM_TLS": "internal",
            "JLLM_HTTP_PORT": str(HTTP_PORT), "JLLM_HTTPS_PORT": str(HTTPS_PORT), "JLLM_IMAGE": IMAGE,
            "JLLM_TOKEN_KEY": __import__("base64").b64encode(secrets.token_bytes(32)).decode(),
            "POSTGRES_PASSWORD": secrets.token_hex(12), "LITELLM_MASTER_KEY": self.master,
            "LITELLM_DB_PASSWORD": secrets.token_hex(12), "JLLM_LITELLM_URL": "http://litellm:4000",
            "JLLM_LITELLM_MASTER_KEY": "$${LITELLM_MASTER_KEY}",
        }
        with open(self.env_file, "w") as f:
            f.write("".join(f"{k}={v}\n" for k, v in env.items()))
        os.chmod(self.env_file, 0o600)

    def compose(self, *args, check=True, capture=False):
        cmd = ["docker", "compose", "-p", PROJECT, "--env-file", self.env_file,
               "-f", os.path.join(COMPOSE_DIR, "compose.yaml"),
               "-f", os.path.join(COMPOSE_DIR, "test", "compose.litellm-fake.yaml"),
               "--profile", "litellm", *args]
        return subprocess.run(cmd, cwd=COMPOSE_DIR, check=check, text=True,
                              stdout=subprocess.PIPE if capture else None, stderr=subprocess.STDOUT if capture else None)

    def up(self):
        self.compose("up", "-d")

    def down(self):
        self.compose("down", "-v", "--remove-orphans", check=False)
        subprocess.run(["rm", "-rf", self.work], check=False)

    def admin_password(self, timeout=120):
        deadline = time.time() + timeout
        while time.time() < deadline:
            out = self.compose("logs", "jllm-web", capture=True, check=False).stdout or ""
            m = re.search(r"Generated password for administrator 'admin': (\S+)", out)
            if m:
                return m.group(1)
            time.sleep(2)
        raise RuntimeError("admin password not found in the jllm-web log")

    def wait_litellm(self, timeout=180):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{LITELLM_PORT}/health/liveliness", timeout=3):
                    return
            except Exception:
                time.sleep(2)
        raise RuntimeError("litellm did not come up")

    def litellm(self, method, path, body=None):
        req = urllib.request.Request(f"http://127.0.0.1:{LITELLM_PORT}{path}", method=method,
                                     data=None if body is None else json.dumps(body).encode(),
                                     headers={"Authorization": f"Bearer {self.master}", "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=15) as r:
            return json.loads(r.read() or b"null")

    def litellm_key(self, alias):
        """The LiteLLM key object with this alias (the JLLM user id), or None."""
        keys = self.litellm("GET", "/key/list?return_full_object=true&size=100&key_alias=" + urllib.parse.quote(alias)).get("keys", [])
        return next((k for k in keys if isinstance(k, dict) and k.get("key_alias") == alias), None)


class Api:
    """A signed-in jllm-web session (cookie jar)."""

    def __init__(self, base=BASE):
        self.base = base
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar),
                                                  urllib.request.HTTPSHandler(context=_CTX))

    def call(self, method, path, body=None, timeout=30):
        """Returns (status, parsed-json-or-text)."""
        req = urllib.request.Request(self.base + path, method=method,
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

    def login(self, user, password):
        s, b = self.call("POST", "/api/login", {"id": user, "password": password})
        if s != 200:
            raise RuntimeError(f"login {user}: {s} {b}")
        return b

    def new_chat(self):
        s, b = self.call("POST", "/api/chat", {})
        if s != 200:
            raise RuntimeError(f"new chat: {s} {b}")
        return b["chatId"]

    def send(self, chat, text):
        return self.call("POST", f"/api/chat/{chat}/messages", {"text": text})

    def events(self, chat, until="run_finished", timeout=90):
        """Reads the chat's SSE stream from the start until the event type `until`; returns [(type, data)]."""
        req = urllib.request.Request(f"{self.base}/api/chat/{chat}/events", headers={"Accept": "text/event-stream"})
        out, etype = [], None
        deadline = time.time() + timeout
        with self.opener.open(req, timeout=timeout) as r:
            while time.time() < deadline:
                line = r.readline()
                if not line:
                    break
                line = line.decode("utf-8", "replace").rstrip("\n")
                if line.startswith("event:"):
                    etype = line[6:].strip()
                elif line.startswith("data:") and etype:
                    try:
                        data = json.loads(line[5:])
                    except ValueError:
                        data = {}
                    out.append((etype, data.get("data", data)))
                    if etype == until:
                        break
        return out

    def run(self, text, timeout=90):
        """Starts a chat run and waits for it to end. Returns (events, start_status)."""
        chat = self.new_chat()
        s, _ = self.send(chat, text)
        if s >= 300:
            return [], s
        return self.events(chat, timeout=timeout), s


def reply_text(events):
    """The concatenated assistant text of a run (non-streamed `text` events or streamed deltas)."""
    parts = []
    for t, d in events:
        if t in ("text", "text_delta") and isinstance(d, dict):
            parts.append(d.get("text") or d.get("delta") or "")
    return "".join(parts)


def errors(events):
    return [str(d.get("message", d)) for t, d in events if t == "error" and isinstance(d, dict)]
