#!/usr/bin/env python3
"""E-2 deterministic fake provider (E2-INTEGRATION-DRYRUN-PLAN rev 2). OpenAI-compatible, non-streaming only.

The answer to a request is a pure function of (requested model, task id): the task id is read from the last user message
(``E2 task <id>``) and the reply is ``yes`` when fixture.json says that model is right on that task, else ``no``. Usage is
the fixture's exact usage, so every cost is exact. It is the run's independent witness: every request it received is
logged (arrival, model, task, reply), and it refuses everything after a HARD cap (default 1,500), so a driver defect can
never turn into unbounded traffic.

  POST /v1/chat/completions   the answer above; 400 for a stream request, an unknown model or no task id; 429 after the cap
  GET  /__log                 every request received, in order
  GET  /__count               {"received": n, "cap": cap}

Usage: e2-fake-provider.py FIXTURE PORT [CAP] [BIND]. BIND defaults to 127.0.0.1 (0.0.0.0 inside a container).
"""
import json
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TASK = re.compile(r"E2 task ([a-z]-s[0-9]-[0-9]{3})\b")


class Fake:
    def __init__(self, fixture, cap):
        self.answers = fixture["answers"]
        self.usage = dict(fixture["usage"])
        self.usage["total_tokens"] = self.usage["prompt_tokens"] + self.usage["completion_tokens"]
        self.cap = cap
        self.log = []
        self.lock = threading.Lock()

    def answer(self, req):
        """(status, body, log entry) for one chat request. Pure apart from the cap counter."""
        model = req.get("model") if isinstance(req, dict) else None
        msgs = req.get("messages") if isinstance(req, dict) else None
        user = [m.get("content") for m in msgs or [] if isinstance(m, dict) and m.get("role") == "user"
                and isinstance(m.get("content"), str)]
        m = TASK.search(user[-1]) if user else None
        task = m.group(1) if m else None
        with self.lock:
            n = len(self.log) + 1
            entry = {"n": n, "at": time.time(), "model": model, "task": task, "stream": bool(req.get("stream"))
                     if isinstance(req, dict) else False, "status": None, "reply": None}
            self.log.append(entry)
        if n > self.cap:
            entry["status"] = 429
            return 429, {"error": {"message": "e2 fake: hard request cap reached", "type": "rate_limit_error"}}, entry
        if entry["stream"] or model not in self.answers or task is None or task not in self.answers[model]:
            entry["status"] = 400
            return 400, {"error": {"message": "e2 fake: stream, unknown model or no known task id", "type":
                                   "invalid_request_error"}}, entry
        reply = "yes" if self.answers[model][task] else "no"
        entry["status"], entry["reply"] = 200, reply
        return 200, {"id": f"chatcmpl-e2-{n}", "object": "chat.completion", "created": 1700000000, "model": model,
                     "choices": [{"index": 0, "message": {"role": "assistant", "content": reply},
                                  "finish_reason": "stop"}], "usage": dict(self.usage)}, entry


def handler(fake):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            pass

        def _json(self, status, obj):
            data = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):  # noqa: N802
            with fake.lock:
                if self.path == "/__log":
                    return self._json(200, list(fake.log))
                if self.path == "/__count":
                    return self._json(200, {"received": len(fake.log), "cap": fake.cap})
            self._json(404, {})

        def do_POST(self):  # noqa: N802
            raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
            if not self.path.endswith("/chat/completions"):
                return self._json(404, {})
            try:
                req = json.loads(raw or b"{}")
            except ValueError:
                req = {}
            status, body, _ = fake.answer(req)
            self._json(status, body)
    return H


def main(argv):
    fixture = json.load(open(argv[1]))
    port = int(argv[2])
    cap = int(argv[3]) if len(argv) > 3 else 1500
    bind = argv[4] if len(argv) > 4 else "127.0.0.1"
    ThreadingHTTPServer.daemon_threads = True
    ThreadingHTTPServer((bind, port), handler(Fake(fixture, cap))).serve_forever()


if __name__ == "__main__":
    main(sys.argv)
