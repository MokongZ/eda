"""Local, immutable P0 fixtures. The inbox is a test double, not an EDA endpoint."""
import json
import sys
import time
from reference import canonical
from contextlib import ExitStack, contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import Event, Thread
from urllib.parse import urlsplit

CASES = json.loads(Path(__file__).with_name("cases.json").read_text())
EVENTS = {e["eventId"]: e for e in CASES["events"]}
INBOX_LIMIT = 1000
HOST = "127.0.0.1"


def quality_rows(broken=True):
    case = CASES["scenarios"]["B"]
    return [{"project": "A", "id": str(i), "code": f"R{i}",
             "title": case["invalidValue"] if broken and i in case["invalidTitleAt"] else f"Item {i}"}
            for i in range(1, case["count"] + 1)]


def request(port, path, method="GET", payload=None, timeout=3):
    conn = HTTPConnection(HOST, port, timeout=timeout)
    try:
        conn.request(method, path, json.dumps(payload) if payload is not None else None,
                     {"Content-Type": "application/json"})
        response = conn.getresponse()
        return response.status, json.loads(response.read())
    finally:
        conn.close()


class Handler(BaseHTTPRequestHandler):
    def reply(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        if self.server.role == "task" and self.path == "/events":
            return self.reply(200, CASES["events"])
        if self.server.role == "req":
            if self.path == "/inbox":
                return self.reply(200, self.server.inbox)
            if self.path == "/limited":
                return self.reply(429, {"error": "rate limit"})
            if self.path == "/slow":
                time.sleep(0.15)
                return self.reply(200, {"delayed": True})
            if self.path == "/schema":
                return self.reply(200, CASES["scenarios"]["A"]["rename"])
            if self.path == "/failure":
                return self.reply(503, {"error": "source unavailable"})
            if self.path in ("/quality", "/quality/clean"):
                return self.reply(200, quality_rows(self.path == "/quality"))
            url = urlsplit(self.path)
            if url.path in ("/requirements", "/v1", "/v2", "/interrupted"):
                if url.path == "/interrupted" and url.query == "page=2":
                    return self.reply(503, {"error": "page interrupted"})
                page = url.query or "page=1"
                version = "v1" if url.path == "/v1" else "v2"
                rows = CASES["requirements"][:2] if version == "v1" else CASES["requirements"]
                for i, row in enumerate(rows, 1):
                    if page == f"page={i}":
                        return self.reply(200, {"version": version, "count": len(rows), "items": [row], "next": i+1 if i < len(rows) else None})
                return self.reply(400, {"error": "invalid page"})
        self.reply(404, {"error": "unknown route"})

    def do_POST(self):
        if self.server.role == "req":
            if self.path == "/reset":
                self.server.inbox.clear()
                return self.reply(200, [])
            if self.path == "/inbox":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 < length <= 4096:
                        raise ValueError
                    event = json.loads(self.rfile.read(length))
                    if not any(canonical(event) == canonical(e) for e in CASES["events"]):
                        raise ValueError
                except ValueError:
                    return self.reply(400, {"error": "expected fixture event"})
                if len(self.server.inbox) >= INBOX_LIMIT:
                    return self.reply(429, {"error": "inbox full"})
                self.server.inbox.append(event)
                return self.reply(202, {"received": len(self.server.inbox)})
        elif self.path.startswith("/send/"):
            event = EVENTS.get(self.path[6:])
            if event:
                try:
                    return self.reply(*request(self.server.target, "/inbox", "POST", event))
                except OSError:
                    return self.reply(502, {"error": "receiver unavailable"})
        self.reply(404, {"error": "unknown route"})


@contextmanager
def sources(req_port=0, task_port=0):
    with ExitStack() as stack:
        req, task = [stack.enter_context(HTTPServer((HOST, p), Handler))
                     for p in (req_port, task_port)]
        req.role, req.inbox = "req", []
        task.role, task.target = "task", req.server_port
        for server in (req, task):
            Thread(target=server.serve_forever, args=(0.05,), daemon=True).start()
            stack.callback(server.shutdown)
        yield req.server_port, task.server_port


if __name__ == "__main__":
    with sources(18101, 18102) as ports:
        print("Local requirements/inbox and task ports:", *ports, flush=True)
        try:
            Event().wait()
        except KeyboardInterrupt:
            sys.exit(0)
