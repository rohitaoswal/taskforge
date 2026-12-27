#!/usr/bin/env python3
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse


class DemoHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        if path == "/healthz":
            self._text(200, "ok\n")
            return
        if path in ("/ok", "/secret-ok"):
            self._json(
                200,
                {
                    "status": "ok",
                    "path": path,
                    "idempotencyKey": self.headers.get("Idempotency-Key"),
                    "attempt": self.headers.get("X-TaskForge-Attempt-No"),
                },
            )
            return
        if path == "/fail":
            self._json(503, {"status": "failed", "path": path})
            return
        if path == "/fail500":
            self._json(500, {"status": "failed", "path": path})
            return
        if path == "/slow":
            seconds = self._query_seconds(parsed.query)
            time.sleep(seconds)
            self._json(200, {"status": "ok", "path": path, "sleptSeconds": seconds})
            return
        self._json(404, {"status": "not_found", "path": path})

    def do_HEAD(self):
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.send_header("Connection", "close")
        self.end_headers()

    def do_POST(self):
        self._echo()

    def do_PUT(self):
        self._echo()

    def do_PATCH(self):
        self._echo()

    def do_DELETE(self):
        self._echo()

    def _echo(self):
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length > 0 else b""
        self._json(
            200,
            {
                "status": "ok",
                "method": self.command,
                "body": raw.decode("utf-8", errors="replace"),
                "idempotencyKey": self.headers.get("Idempotency-Key"),
            },
        )

    def _query_seconds(self, query):
        raw = parse_qs(query).get("seconds", ["5"])[0]
        try:
            return max(0.0, min(120.0, float(raw)))
        except ValueError:
            return 5.0

    def _json(self, status, payload):
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def _text(self, status, text):
        body = text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format_string, *args):
        print("%s - %s" % (self.address_string(), format_string % args), flush=True)


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", 8080), DemoHandler)
    print("TaskForge demo HTTP target listening on 0.0.0.0:8080", flush=True)
    server.serve_forever()
