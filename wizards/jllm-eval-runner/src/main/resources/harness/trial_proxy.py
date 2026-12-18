#!/usr/bin/env python3
"""Per-trial model proxy, run inside the agent container (standard library only).

Every harness talks to this proxy, which forwards to the real endpoint. It enforces the run settings (model calls per
task, temperature, output tokens per call, thinking) and counts the tokens, the same way for every harness. It handles
OpenAI chat completions, the OpenAI Responses API and Anthropic Messages.

Files in --out: calls.jsonl (one line per model call, never any header or credential) and summary.json (rewritten after
every call). GET /_proxy/finish cuts the calls still running, waits for their records and returns the summary.
"""

import argparse
import http.client
import json
import math
import os
import socket
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

MODEL_SUFFIXES = ("/chat/completions", "/responses", "/messages")
SKIP_REQUEST_HEADERS = {"connection", "keep-alive", "proxy-connection", "proxy-authorization", "te", "trailers",
                        "transfer-encoding", "upgrade", "host", "content-length", "accept-encoding"}
SKIP_RESPONSE_HEADERS = {"connection", "keep-alive", "transfer-encoding", "content-length", "upgrade", "trailers"}


def api_style(path):
    path = path.split("?", 1)[0].rstrip("/")
    if path.endswith("/chat/completions"):
        return "chat"
    if path.endswith("/responses"):
        return "responses"
    if path.endswith("/messages"):
        return "anthropic"
    return None


def apply_thinking(payload, style, thinking):
    off = thinking == "off"
    effort = "none" if off else thinking
    if style == "responses":
        reasoning = payload.get("reasoning") if isinstance(payload.get("reasoning"), dict) else {}
        reasoning["effort"] = effort
        payload["reasoning"] = reasoning
        include = list(payload.get("include") or [])
        if not off and "reasoning.encrypted_content" not in include:
            include.append("reasoning.encrypted_content")
        payload["include"] = include
    elif style == "anthropic":
        config = payload.get("output_config") if isinstance(payload.get("output_config"), dict) else {}
        if off:
            payload["thinking"] = {"type": "disabled"}
            config.pop("effort", None)
        else:
            payload["thinking"] = {"type": "adaptive"}
            config["effort"] = effort
        if config:
            payload["output_config"] = config
        else:
            payload.pop("output_config", None)
    else:
        model = str(payload.get("model") or "").casefold()
        if "qwen" in model or "gemma" in model:
            template = payload.get("chat_template_kwargs")
            template = template if isinstance(template, dict) else {}
            template["enable_thinking"] = not off
            payload["chat_template_kwargs"] = template
            payload.pop("reasoning_effort", None)
            payload.pop("reasoning", None)
        else:
            payload["reasoning_effort"] = effort


def token_key(payload, style):
    if style == "responses":
        return "max_output_tokens"
    if style == "chat" and "max_completion_tokens" in payload:
        return "max_completion_tokens"
    return "max_tokens"


def estimate_tokens(chars):
    return int(math.ceil(chars / 4.0))


class Usage:
    """What one response said about itself: token counts and the reasoning text."""

    def __init__(self, style):
        self.style = style
        self.seen = False
        self.complete = False
        self.input = 0
        self.output = 0
        self.cache_read = 0
        self.cache_write = 0
        self.thinking = None
        self.reasoning = []
        self.stop = None

    def feed(self, obj):
        if not isinstance(obj, dict):
            return
        getattr(self, "_" + self.style)(obj)

    def _chat(self, obj):
        for choice in obj.get("choices") or []:
            part = choice.get("delta") or choice.get("message") or {}
            text = part.get("reasoning_content") or part.get("reasoning")
            if isinstance(text, str):
                self.reasoning.append(text)
            if choice.get("finish_reason"):
                self.stop = choice["finish_reason"]
        u = obj.get("usage")
        if isinstance(u, dict) and "completion_tokens" in u:
            self.seen = self.complete = True
            cached = (u.get("prompt_tokens_details") or {}).get("cached_tokens") or 0
            self.input = max(0, (u.get("prompt_tokens") or 0) - cached)
            self.cache_read = cached
            self.output = u.get("completion_tokens") or 0
            details = u.get("completion_tokens_details") or {}
            if details.get("reasoning_tokens") is not None:
                self.thinking = details["reasoning_tokens"]

    def _responses(self, obj):
        kind = obj.get("type") or ""
        if kind in ("response.reasoning_text.delta", "response.reasoning_summary_text.delta"):
            self.reasoning.append(obj.get("delta") or "")
        response = obj.get("response") if kind.startswith("response.") else obj
        if not isinstance(response, dict):
            return
        u = response.get("usage")
        if isinstance(u, dict) and "output_tokens" in u:
            self.seen = self.complete = True
            cached = (u.get("input_tokens_details") or {}).get("cached_tokens") or 0
            self.input = max(0, (u.get("input_tokens") or 0) - cached)
            self.cache_read = cached
            self.output = u.get("output_tokens") or 0
            details = u.get("output_tokens_details") or {}
            if details.get("reasoning_tokens") is not None:
                self.thinking = details["reasoning_tokens"]
            self.stop = (response.get("incomplete_details") or {}).get("reason") or response.get("status")

    def _anthropic(self, obj):
        kind = obj.get("type")
        if kind == "message_start":
            self._anthropic_usage((obj.get("message") or {}).get("usage"))
        elif kind == "content_block_delta":
            delta = obj.get("delta") or {}
            if delta.get("type") == "thinking_delta":
                self.reasoning.append(delta.get("thinking") or "")
        elif kind == "message_delta":
            self._anthropic_usage(obj.get("usage"))
            self.stop = (obj.get("delta") or {}).get("stop_reason") or self.stop
            self.complete = self.seen
        elif kind == "message":
            for block in obj.get("content") or []:
                if block.get("type") == "thinking":
                    self.reasoning.append(block.get("thinking") or "")
            self._anthropic_usage(obj.get("usage"))
            self.stop = obj.get("stop_reason")
            self.complete = self.seen

    def _anthropic_usage(self, u):
        if not isinstance(u, dict):
            return
        self.seen = True
        for field, key in (("input", "input_tokens"), ("output", "output_tokens"),
                           ("cache_read", "cache_read_input_tokens"), ("cache_write", "cache_creation_input_tokens")):
            if u.get(key) is not None:
                setattr(self, field, u[key])
        details = u.get("output_tokens_details") or {}
        if details.get("thinking_tokens") is not None:
            self.thinking = details["thinking_tokens"]


class Proxy:
    def __init__(self, upstream, out, max_calls, temperature, max_output, max_model_len, thinking):
        self.upstream = urlsplit(upstream)
        if self.upstream.scheme not in ("http", "https") or not self.upstream.hostname:
            raise ValueError("the upstream must be an http(s) URL")
        self.out = out
        self.max_calls = max_calls
        self.temperature = temperature
        self.max_output = max_output
        self.max_model_len = max_model_len
        self.thinking = thinking
        self.cond = threading.Condition()
        self.claimed = 0
        self.refused = 0
        self.recorded = 0
        self.in_flight = 0
        self.connections = set()
        self.totals = {"input": 0, "output": 0, "thinking": 0, "cache_read": 0, "cache_write": 0}
        self.with_usage = 0
        self.sources = {"reported": 0, "counted": 0, "estimated": 0}
        os.makedirs(out, exist_ok=True)
        open(os.path.join(out, "calls.jsonl"), "a").close()
        with self.cond:
            self._write_summary()

    def connect(self, timeout):
        host, port = self.upstream.hostname, self.upstream.port
        if self.upstream.scheme == "https":
            return http.client.HTTPSConnection(host, port, timeout=timeout, context=ssl.create_default_context())
        return http.client.HTTPConnection(host, port, timeout=timeout)

    def summary(self):
        out = dict(self.totals)
        out.update(calls=self.recorded, forwarded=self.claimed, refused=self.refused, calls_with_usage=self.with_usage,
                   coverage=(self.with_usage / self.recorded) if self.recorded else None, sources=dict(self.sources))
        return out

    def _write_summary(self):
        path = os.path.join(self.out, "summary.json")
        with open(path + ".tmp", "w") as f:
            json.dump(self.summary(), f, indent=2)
        os.replace(path + ".tmp", path)

    def claim(self):
        with self.cond:
            if self.claimed >= self.max_calls:
                self.refused += 1
                self._append({"refused": True, "reason": "max_calls", "limit": self.max_calls})
                self._write_summary()
                return False
            self.claimed += 1
            self.in_flight += 1
            return True

    def _append(self, record):
        record["time"] = round(time.time(), 3)
        with open(os.path.join(self.out, "calls.jsonl"), "a") as f:
            f.write(json.dumps(record) + "\n")

    def record(self, record, usage):
        thinking, source = self.thinking_of(usage, record.get("model"))
        record.update(input=usage.input, output=usage.output, cache_read=usage.cache_read,
                      cache_write=usage.cache_write, thinking=thinking, thinking_source=source,
                      usage=usage.seen, partial=not usage.complete, stop=usage.stop)
        with self.cond:
            self._append(record)
            self.recorded += 1
            if usage.complete:
                self.with_usage += 1
            for key in self.totals:
                self.totals[key] += record[key]
            if source:
                self.sources[source] += 1
            self.in_flight -= 1
            self._write_summary()
            self.cond.notify_all()

    def thinking_of(self, usage, model):
        text = "".join(usage.reasoning)
        if not usage.complete:
            return 0, None  # cut off before its usage arrived: partial, not estimated
        if usage.thinking is not None and (usage.thinking > 0 or not text):
            return int(usage.thinking), "reported"
        if not text:
            return 0, None
        counted = self.tokenize(model, text)
        count, source = (counted, "counted") if counted is not None else (estimate_tokens(len(text)), "estimated")
        return min(count, usage.output), source  # thinking is part of the output

    def tokenize(self, model, text):
        prefix = self.upstream.path.rstrip("/")
        if prefix.endswith("/v1"):
            prefix = prefix[:-3]
        conn = None
        try:
            conn = self.connect(10)
            body = json.dumps({"model": model, "prompt": text, "content": text, "add_special_tokens": False})
            conn.request("POST", prefix + "/tokenize", body, {"Content-Type": "application/json"})
            response = conn.getresponse()
            if response.status != 200:
                return None
            data = json.loads(response.read())
            if isinstance(data.get("count"), int):
                return data["count"]
            if isinstance(data.get("tokens"), list):
                return len(data["tokens"])
        except (OSError, ValueError, AttributeError, http.client.HTTPException):
            pass
        finally:
            if conn is not None:
                conn.close()
        return None

    def rewrite(self, payload, style, body_len):
        apply_thinking(payload, style, self.thinking)
        payload["temperature"] = self.temperature
        if style == "anthropic":
            payload.pop("top_p", None)
            payload.pop("top_k", None)
        key = token_key(payload, style)
        requested = payload.get(key)
        limit = self.max_output
        if isinstance(requested, int) and not isinstance(requested, bool) and requested > 0:
            limit = min(requested, limit)
        # the prompt size is not known before the call: a deliberately high estimate from the request size
        room = self.max_model_len - int(math.ceil(body_len / 3.0))
        payload[key] = max(1, min(limit, room))
        if style == "chat" and payload.get("stream") is True:
            options = payload.get("stream_options")
            options = options if isinstance(options, dict) else {}
            options["include_usage"] = True
            payload["stream_options"] = options
        return key

    def finish(self):
        with self.cond:
            for sock in list(self.connections):
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
            self.cond.wait_for(lambda: self.in_flight == 0, timeout=20)
            return self.summary()


def handler_for(proxy):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.0"

        def log_message(self, *_args):
            pass

        def do_GET(self):  # noqa: N802
            if self.path == "/_proxy/finish":
                self._json(200, proxy.finish())
            else:
                self._forward(self._body(), None)

        def do_DELETE(self):  # noqa: N802
            self._forward(self._body(), None)

        def do_POST(self):  # noqa: N802
            body = self._body()
            style = api_style(self.path)
            if style is None:
                self._forward(body, None)
                return
            try:
                payload = json.loads(body)
            except ValueError:
                payload = None
            if not isinstance(payload, dict):
                self._json(400, {"error": {"type": "invalid_request_error", "message": "the body is not a JSON object"}})
                return
            if not proxy.claim():
                self._json(400, {"type": "error", "error": {"type": "max_agent_turns_exceeded",
                           "message": "maximum model call budget of %d was reached" % proxy.max_calls}})
                return
            usage = Usage(style)
            record = {"path": self.path.split("?", 1)[0], "api": style, "model": payload.get("model")}
            started = time.time()
            try:
                key = proxy.rewrite(payload, style, len(body))
                record.update(temperature=payload.get("temperature"), max_tokens=payload.get(key),
                              reasoning_effort=payload.get("reasoning_effort") or (payload.get("reasoning") or {}).get("effort")
                              or (payload.get("output_config") or {}).get("effort"),
                              thinking_control=payload.get("chat_template_kwargs") or payload.get("thinking"),
                              stream=bool(payload.get("stream")))
                self._forward(json.dumps(payload).encode("utf-8"), usage, record)
            except Exception as e:  # noqa: BLE001 - the call is recorded whatever happened
                record["error"] = type(e).__name__
            finally:
                record["duration_ms"] = int((time.time() - started) * 1000)
                proxy.record(record, usage)

        def _body(self):
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                return self.rfile.read(length)
            if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
                parts = []
                while True:
                    size = int(self.rfile.readline().split(b";", 1)[0], 16)
                    if size == 0:
                        self.rfile.readline()
                        return b"".join(parts)
                    parts.append(self.rfile.read(size))
                    self.rfile.readline()
            return b""

        def _json(self, status, obj):
            data = json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _forward(self, body, usage, record=None):
            headers = {k: v for k, v in self.headers.items() if k.lower() not in SKIP_REQUEST_HEADERS}
            headers["Accept-Encoding"] = "identity"
            conn = proxy.connect(7200)
            sock = None
            started = False
            try:
                conn.connect()
                sock = conn.sock
                with proxy.cond:
                    proxy.connections.add(sock)
                conn.request(self.command, self.path, body or None, headers)
                response = conn.getresponse()
                if record is not None:
                    record["status"] = response.status
                self.send_response(response.status)
                for k, v in response.getheaders():
                    if k.lower() not in SKIP_RESPONSE_HEADERS and k.lower() not in ("server", "date"):
                        self.send_header(k, v)
                self.end_headers()
                started = True
                sse = "text/event-stream" in (response.getheader("Content-Type") or "")
                buffered = []
                pending = b""
                client_open = True
                while True:
                    chunk = response.read1(65536)
                    if not chunk:
                        break
                    if usage is not None:
                        if sse:
                            pending += chunk
                            lines = pending.split(b"\n")
                            pending = lines.pop()
                            for line in lines:
                                self._event(usage, line)
                        else:
                            buffered.append(chunk)
                    if client_open:
                        try:
                            self.wfile.write(chunk)
                            self.wfile.flush()
                        except OSError:
                            client_open = False
                            break
                if usage is not None:
                    if sse:
                        self._event(usage, pending)
                    elif response.status < 400:
                        try:
                            usage.feed(json.loads(b"".join(buffered)))
                        except ValueError:
                            pass
            except (OSError, http.client.HTTPException) as e:
                if record is not None:
                    record["error"] = type(e).__name__
                if not started:
                    try:
                        self._json(502, {"error": {"type": "upstream_error", "message": type(e).__name__}})
                    except OSError:
                        pass
            finally:
                if sock is not None:
                    with proxy.cond:
                        proxy.connections.discard(sock)
                conn.close()

        @staticmethod
        def _event(usage, line):
            line = line.strip()
            if not line.startswith(b"data:"):
                return
            data = line[5:].strip()
            if not data or data == b"[DONE]":
                return
            try:
                usage.feed(json.loads(data))
            except ValueError:
                pass

    return Handler


def serve(proxy, port):
    server = ThreadingHTTPServer(("127.0.0.1", port), handler_for(proxy))
    server.daemon_threads = True
    return server


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--upstream", required=True, help="scheme://host[:port][/path] of the model endpoint")
    p.add_argument("--out", required=True)
    p.add_argument("--port", type=int, default=8787)
    p.add_argument("--max-calls", type=int, required=True)
    p.add_argument("--temperature", type=float, required=True)
    p.add_argument("--max-output", type=int, required=True)
    p.add_argument("--max-model-len", type=int, required=True)
    p.add_argument("--thinking", required=True)
    a = p.parse_args()
    serve(Proxy(a.upstream, a.out, a.max_calls, a.temperature, a.max_output, a.max_model_len, a.thinking), a.port).serve_forever()


if __name__ == "__main__":
    main()
