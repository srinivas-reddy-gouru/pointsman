#!/usr/bin/env python3
"""A LOCAL recording notification sink for the recovery acceptance drill (decision D3-5): Alertmanager's webhook posts
here, inside the drill's own compose network, and every notification is appended as one JSON line. Nothing is
forwarded anywhere; there is no external recipient. Read back with `cat /records/alerts.jsonl`."""
import http.server
import json
import sys
import time

OUT = sys.argv[1] if len(sys.argv) > 1 else "/records/alerts.jsonl"


class Sink(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)) or 0)
        try:
            payload = json.loads(body)
        except ValueError:
            payload = {"unparseable": body.decode("utf-8", "replace")}
        with open(OUT, "a") as f:
            for alert in payload.get("alerts", []):
                f.write(json.dumps({"received_at": time.time(), "status": alert.get("status"),
                                    "alertname": alert.get("labels", {}).get("alertname"),
                                    "labels": alert.get("labels", {}),
                                    # the alert's own event times (batch 53): a resolution must END after the repair
                                    "startsAt": alert.get("startsAt"), "endsAt": alert.get("endsAt")},
                                   sort_keys=True) + "\n")
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    open(OUT, "a").close()
    http.server.ThreadingHTTPServer(("0.0.0.0", 9099), Sink).serve_forever()
