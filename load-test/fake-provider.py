#!/usr/bin/env python3
"""A CONTROLLABLE OpenAI-compatible provider for the provider-fault drill (v1 qualification gate 4, Q04.13-Q04.15).

One process per port. Its mode is set at run time and it keeps its own log of every request it received, which is the
drill's independent witness: how many attempts reached the provider, when, and whether the caller hung up while it was
still generating.

  POST /v1/chat/completions   answers according to the mode:
      ok            200; a JSON completion, or an SSE stream of 3 content chunks then [DONE] (usage 25 in / 50 out)
      429           429 with Retry-After: <retry_after> and an OpenAI-shaped error body
      500           500 with an OpenAI-shaped error body
      partial-close stream: 200, two content chunks, then the socket is closed without [DONE]
      garbage       stream: 200 headers, bytes that are not SSE, then the socket is closed
      slow          stream: one content chunk per second for up to 30 s; a write that fails records the disconnect
  POST /__mode    {"mode": "...", "retry_after": 5}
  GET  /__log     every request: arrival time, stream flag, the mode that answered, the disconnect time if the caller left
  POST /__reset   clears the log

Usage: fake-provider.py <port>. Binds 127.0.0.1 only.
"""
import json, sys, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

STATE = {'mode': 'ok', 'retry_after': 5}
LOG = []
LOCK = threading.Lock()


def chunk(content=None, finish=None, usage=None):
    body = {'id': 'chatcmpl-fake', 'object': 'chat.completion.chunk', 'created': 1700000000, 'model': 'gpt-fault',
            'choices': [] if usage and content is None and finish is None else
            [{'index': 0, 'delta': {} if content is None else {'role': 'assistant', 'content': content},
              'finish_reason': finish}]}
    if usage:
        body['usage'] = usage
    return ('data: ' + json.dumps(body) + '\n\n').encode()


USAGE = {'prompt_tokens': 25, 'completion_tokens': 50, 'total_tokens': 75}


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args):
        pass

    def _json(self, status, obj, extra=None):
        data = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == '/__log':
            with LOCK:
                self._json(200, LOG)
        else:
            self._json(404, {})

    def do_POST(self):
        length = int(self.headers.get('Content-Length') or 0)
        raw = self.rfile.read(length) if length else b''
        if self.path == '/__mode':
            STATE.update(json.loads(raw or b'{}'))
            return self._json(200, STATE)
        if self.path == '/__reset':
            with LOCK:
                LOG.clear()
            return self._json(200, {})
        if not self.path.endswith('/chat/completions'):
            return self._json(404, {})
        try:
            req = json.loads(raw or b'{}')
        except ValueError:
            req = {}
        mode = STATE['mode']
        entry = {'at': time.time(), 'stream': bool(req.get('stream')), 'mode': mode, 'disconnected_at': None,
                 'marker': next((m.get('content') for m in req.get('messages', []) if isinstance(m.get('content'), str)), '')[:80]}
        with LOCK:
            LOG.append(entry)
        if mode == '429':
            return self._json(429, {'error': {'message': 'rate limited (fake)', 'type': 'rate_limit_error', 'code': 'rate_limit_exceeded'}},
                              {'Retry-After': str(STATE['retry_after'])})
        if mode == '500':
            return self._json(500, {'error': {'message': 'upstream failure (fake)', 'type': 'server_error'}})
        if not entry['stream']:
            return self._json(200, {'id': 'chatcmpl-fake', 'object': 'chat.completion', 'created': 1700000000, 'model': 'gpt-fault',
                                    'choices': [{'index': 0, 'message': {'role': 'assistant', 'content': 'A fake answer.'},
                                                 'finish_reason': 'stop'}], 'usage': USAGE})
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-cache')
        self.send_header('Connection', 'close')
        self.end_headers()
        try:
            if mode == 'garbage':
                self.wfile.write(b'this is not server-sent events\x00\x01\n')
                self.wfile.flush()
                self.close_connection = True
                return
            if mode == 'partial-close':
                self.wfile.write(chunk('Partial ')); self.wfile.write(chunk('answer ')); self.wfile.flush()
                self.close_connection = True
                return
            if mode == 'slow':
                for i in range(30):
                    self.wfile.write(chunk('word%d ' % i)); self.wfile.flush()
                    time.sleep(1)
            else:
                for word in ('A ', 'fake ', 'answer.'):
                    self.wfile.write(chunk(word))
            self.wfile.write(chunk(None, 'stop'))
            self.wfile.write(chunk(usage=USAGE))
            self.wfile.write(b'data: [DONE]\n\n')
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            entry['disconnected_at'] = time.time()
        self.close_connection = True


if __name__ == '__main__':
    ThreadingHTTPServer.daemon_threads = True
    ThreadingHTTPServer(('127.0.0.1', int(sys.argv[1])), Handler).serve_forever()
