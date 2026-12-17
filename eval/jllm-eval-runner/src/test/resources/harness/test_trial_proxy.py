"""The trial proxy against a fake model server, for each API style. Run: python test_trial_proxy.py <folder of trial_proxy.py>"""

import json
import os
import shutil
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, sys.argv.pop(1))
import trial_proxy  # noqa: E402


class FakeModel(BaseHTTPRequestHandler):
    reply = None  # (content type, body bytes)
    tokenize = None  # token count, None: no tokenize endpoint
    requests = []

    def log_message(self, *_args):
        pass

    def do_POST(self):  # noqa: N802
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/tokenize"):
            if FakeModel.tokenize is None:
                self.send_error(404)
                return
            content_type, data = "application/json", json.dumps({"count": FakeModel.tokenize}).encode()
        else:
            FakeModel.requests.append(body)
            content_type, data = FakeModel.reply
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def start(server):
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return "http://127.0.0.1:%d" % server.server_address[1]


def as_json(obj):
    return "application/json", json.dumps(obj).encode()


def as_sse(events):
    return "text/event-stream", "".join("data: %s\n\n" % json.dumps(e) for e in events).encode()


class ProxyTest(unittest.TestCase):
    def setUp(self):
        FakeModel.requests = []
        FakeModel.tokenize = None
        self.out = tempfile.mkdtemp()
        self.model = ThreadingHTTPServer(("127.0.0.1", 0), FakeModel)
        self.proxy = trial_proxy.Proxy(start(self.model) + "/v1", self.out, 3, 1.0, 32768, 200000, "high")
        self.server = trial_proxy.serve(self.proxy, 0)
        self.url = start(self.server)

    def tearDown(self):
        for s in (self.server, self.model):
            s.shutdown()
            s.server_close()
        shutil.rmtree(self.out, ignore_errors=True)

    def call(self, path, payload):
        request = urllib.request.Request(self.url + path, json.dumps(payload).encode(),
                                         {"Content-Type": "application/json", "Authorization": "Bearer very-secret"})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(request, timeout=10) as r:
                r.read()
                status = r.status
        except urllib.error.HTTPError as e:
            status = e.code
            e.close()
        with self.proxy.cond:
            self.proxy.cond.wait_for(lambda: self.proxy.in_flight == 0, timeout=10)
        return status

    def calls(self):
        with open(os.path.join(self.out, "calls.jsonl")) as f:
            return [json.loads(line) for line in f]

    def test_chat_usage_and_reported_thinking(self):
        FakeModel.reply = as_json({"choices": [{"message": {"content": "ok"}, "finish_reason": "stop"}], "usage": {
            "prompt_tokens": 100, "completion_tokens": 40, "prompt_tokens_details": {"cached_tokens": 30},
            "completion_tokens_details": {"reasoning_tokens": 25}}})
        self.assertEqual(200, self.call("/v1/chat/completions", {"model": "other"}))
        s = self.proxy.summary()
        self.assertEqual((70, 30, 40, 25), (s["input"], s["cache_read"], s["output"], s["thinking"]))
        self.assertEqual(1.0, s["coverage"])
        self.assertEqual(1, s["sources"]["reported"])

    def test_chat_stream_asks_for_usage_and_counts_reasoning(self):
        FakeModel.tokenize = 7
        FakeModel.reply = as_sse([
            {"choices": [{"delta": {"reasoning_content": "let me think"}}]},
            {"choices": [], "usage": {"prompt_tokens": 10, "completion_tokens": 20}}])
        self.call("/v1/chat/completions", {"model": "Qwen3", "stream": True})
        self.assertTrue(FakeModel.requests[0]["stream_options"]["include_usage"])
        self.assertEqual((7, "counted"), (self.calls()[0]["thinking"], self.calls()[0]["thinking_source"]))

    def test_estimate_without_tokenize(self):
        FakeModel.reply = as_json({"choices": [{"message": {"reasoning_content": "x" * 40}}],
                                   "usage": {"prompt_tokens": 10, "completion_tokens": 20}})
        self.call("/v1/chat/completions", {"model": "Qwen3"})
        self.assertEqual((10, "estimated"), (self.calls()[0]["thinking"], self.calls()[0]["thinking_source"]))

    def test_cut_stream_is_partial_not_estimated(self):
        FakeModel.reply = as_sse([{"choices": [{"delta": {"reasoning_content": "x" * 400}}]}])
        self.call("/v1/chat/completions", {"model": "Qwen3", "stream": True})
        line = self.calls()[0]
        self.assertTrue(line["partial"])
        self.assertIsNone(line["thinking_source"])
        self.assertEqual(0, self.proxy.summary()["coverage"])

    def test_thinking_switch_for_qwen_and_gemma(self):
        FakeModel.reply = as_json({"usage": {"prompt_tokens": 1, "completion_tokens": 1}})
        for model in ("Qwen3.6-35B", "gemma-4"):
            self.call("/v1/chat/completions", {"model": model, "reasoning_effort": "low"})
        for sent in FakeModel.requests:
            self.assertEqual({"enable_thinking": True}, sent["chat_template_kwargs"])
            self.assertNotIn("reasoning_effort", sent)

    def test_thinking_effort_for_other_chat_models(self):
        FakeModel.reply = as_json({"usage": {"prompt_tokens": 1, "completion_tokens": 1}})
        self.call("/v1/chat/completions", {"model": "grok-4"})
        self.assertEqual("high", FakeModel.requests[0]["reasoning_effort"])
        self.assertNotIn("chat_template_kwargs", FakeModel.requests[0])

    def test_responses(self):
        FakeModel.reply = as_sse([{"type": "response.completed", "response": {"status": "completed", "usage": {
            "input_tokens": 50, "output_tokens": 30, "input_tokens_details": {"cached_tokens": 10},
            "output_tokens_details": {"reasoning_tokens": 12}}}}])
        self.call("/v1/responses", {"model": "gpt-5", "stream": True})
        sent = FakeModel.requests[0]
        self.assertEqual("high", sent["reasoning"]["effort"])
        self.assertIn("reasoning.encrypted_content", sent["include"])
        self.assertEqual(32768, sent["max_output_tokens"])
        s = self.proxy.summary()
        self.assertEqual((40, 10, 30, 12), (s["input"], s["cache_read"], s["output"], s["thinking"]))

    def test_anthropic_stream(self):
        FakeModel.reply = as_sse([
            {"type": "message_start", "message": {"usage": {"input_tokens": 9, "output_tokens": 1,
                                                            "cache_read_input_tokens": 5, "cache_creation_input_tokens": 3}}},
            {"type": "content_block_delta", "delta": {"type": "thinking_delta", "thinking": "y" * 80}},
            {"type": "message_delta", "delta": {"stop_reason": "end_turn"}, "usage": {"output_tokens": 60}}])
        self.call("/v1/messages", {"model": "claude", "stream": True, "max_tokens": 1000})
        sent = FakeModel.requests[0]
        self.assertEqual({"type": "adaptive"}, sent["thinking"])
        self.assertEqual("high", sent["output_config"]["effort"])
        self.assertEqual(1000, sent["max_tokens"])
        s = self.proxy.summary()
        self.assertEqual((9, 5, 3, 60, 20), (s["input"], s["cache_read"], s["cache_write"], s["output"], s["thinking"]))
        self.assertEqual(1, s["sources"]["estimated"])

    def test_turn_limit(self):
        FakeModel.reply = as_json({"usage": {"prompt_tokens": 1, "completion_tokens": 1}})
        for _ in range(3):
            self.assertEqual(200, self.call("/v1/chat/completions", {"model": "m"}))
        self.assertEqual(400, self.call("/v1/chat/completions", {"model": "m"}))
        self.assertEqual(3, len(FakeModel.requests))
        s = self.proxy.summary()
        self.assertEqual((3, 3, 1), (s["calls"], s["forwarded"], s["refused"]))
        self.assertTrue(self.calls()[-1]["refused"])

    def test_output_clamp_and_temperature(self):
        FakeModel.reply = as_json({"usage": {"prompt_tokens": 1, "completion_tokens": 1}})
        self.call("/v1/chat/completions", {"model": "m", "max_tokens": 999999, "temperature": 0})
        self.assertEqual(32768, FakeModel.requests[0]["max_tokens"])
        self.assertEqual(1.0, FakeModel.requests[0]["temperature"])
        self.proxy.max_model_len = 40000
        self.call("/v1/chat/completions", {"model": "m", "messages": [{"role": "user", "content": "a" * 60000}]})
        room = FakeModel.requests[1]["max_tokens"]
        self.assertLess(room, 20100)
        self.assertGreater(room, 19000)

    def test_no_credentials_in_the_files(self):
        FakeModel.reply = as_json({"usage": {"prompt_tokens": 1, "completion_tokens": 1}})
        self.call("/v1/chat/completions", {"model": "m"})
        for name in os.listdir(self.out):
            with open(os.path.join(self.out, name)) as f:
                self.assertNotIn("very-secret", f.read())


if __name__ == "__main__":
    unittest.main()
