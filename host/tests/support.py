"""Loopback HTTP fixtures. No headset, desktop or personal config is used."""

import io
import json
import os
import secrets
import subprocess
import sys
import tempfile
import threading
import unittest
from collections import deque
from contextlib import redirect_stderr, redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


HOST = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HOST))

import pico_drop
from pico_config import save_config
from pico_protocol import Headset


class StubHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def handle_api(self):
        # Local port discovery can probe a new listener before the CLI connects.
        if self.command == "GET" and self.path == "/" and "Authorization" not in self.headers:
            self.send_error(404)
            return
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        call = SimpleNamespace(method=self.command, path=self.path, headers=self.headers, body=raw)
        self.server.calls.append(call)
        if not self.server.responses:
            self.send_error(500)
            return
        status, data, headers = self.server.responses.popleft()
        if callable(data):
            data = data(call)
        if isinstance(data, bytes):
            body = data
            mime = "application/octet-stream"
        else:
            body = json.dumps(data, ensure_ascii=False).encode("utf-8")
            mime = "application/json"
        self.send_response(status)
        self.send_header("Connection", "close")
        self.send_header("Content-Type", mime)
        headers.setdefault("Content-Length", str(len(body)))
        for key, value in headers.items():
            if value is not None:
                self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    do_POST = do_PUT = do_GET = do_DELETE = handle_api


class HostCase(unittest.TestCase):
    def start_server(self, server):
        thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
        thread.start()
        self.addCleanup(thread.join, 2)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.config = self.root / "private" / "config.json"
        env = patch.dict(os.environ, {
            "PICODROP_CONFIG": str(self.config),
            "PYTHONDONTWRITEBYTECODE": "1",
            "PYTHONIOENCODING": "utf-8",
        })
        env.start()
        self.addCleanup(env.stop)
        self.upstream = ThreadingHTTPServer(("localhost", 0), StubHandler)
        self.calls = self.upstream.calls = []
        self.upstream.responses = deque()
        self.start_server(self.upstream)
        self.url = "http://localhost:%d" % self.upstream.server_port
        self.token = secrets.token_urlsafe(32)
        self.client = Headset(self.url, self.token)

    def reply(self, data, status=200, **headers):
        self.upstream.responses.append((status, data, headers))

    def paired(self):
        save_config(self.client)

    def run_cli(self, *args, stdin="", script="pico-drop"):
        return subprocess.run(
            [sys.executable, "-B", str(HOST / script), *args],
            cwd=str(self.root), input=stdin, encoding="utf-8",
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15,
        )

    def command(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = pico_drop.main(list(args))
        self.assertNotIn(self.token, out.getvalue() + err.getvalue())
        return status, out.getvalue(), err.getvalue()

    def assert_requests(self, expected):
        self.assertEqual([(c.method, c.path) for c in self.calls], expected)
        for call in self.calls:
            if call.path == "/v1/pair":
                self.assertNotIn("Authorization", call.headers)
            else:
                self.assertEqual(call.headers.get("Authorization"), "Bearer " + self.token)
            if call.method != "GET":
                self.assertEqual(call.headers.get("Content-Length"), str(len(call.body)))
        self.assertFalse(self.upstream.responses)
