"""Loopback fake for the report AI browser acceptance test. No real provider or secrets."""

from collections import Counter
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import sys

from ai_service.report_analysis import parse_input


class Handler(BaseHTTPRequestHandler):
    calls = Counter()

    def reply(self, status, data):
        raw = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, *args):
        pass

    def do_GET(self):
        self.reply(200, self.calls if self.path == "/stats" else {"status": "ok"})

    def do_POST(self):
        if self.path != "/chat/completions" or self.headers.get("Authorization") != "Bearer synthetic-report-ai-key":
            self.reply(404, {})
            return
        try:
            data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            panel = parse_input(json.loads(data["messages"][1]["content"]))
            first = panel["readings"][0]
            value = first["value"]
            if value not in ("124.01", "125.02", "6.21", "5.55", "3.41", "2.09"):
                self.reply(400, {})
                return
        except (ValueError, TypeError, KeyError, IndexError):
            self.reply(400, {})
            return
        self.calls[value] += 1
        plan = {"highlights": [first["code"]], "next": "VERIFY_READING"}
        if value == "5.55":
            plan["text"] = "invalid payload must not be displayed"
        self.reply(200, {"choices": [{"finish_reason": "stop", "message": {"content": json.dumps(plan)}}]})


if __name__ == "__main__":
    with HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler) as server:
        server.serve_forever()
