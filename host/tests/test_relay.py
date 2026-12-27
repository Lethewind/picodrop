import hashlib
import http.client
import io
import json
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stderr, redirect_stdout
from types import SimpleNamespace
from unittest.mock import patch

from support import HostCase
from pico_protocol import BINARY, CHUNK_SIZE, MAX_JSON, MAX_SIZE, MAX_TEXT, now_ms
from pico_relay import ASSETS, CODE_LIFETIME, TOKEN_LIFETIME, WEB_DIR, RelayServer, access_url


class RelayTests(HostCase):
    def setUp(self):
        super().setUp()
        self.assets = WEB_DIR
        if not all((WEB_DIR / filename).is_file() for filename, _ in ASSETS.values()):
            self.assets = self.root / "pages"
            self.assets.mkdir()
            for filename, _ in ASSETS.values():
                (self.assets / filename).write_text("fixture " + filename, encoding="utf-8")
        self.relay = RelayServer(("localhost", 0), self.client, self.assets)
        self.start_server(self.relay)
        self.origin = "http://localhost:%d" % self.relay.server_port
        self.browser = None

    def call(self, method, path, data=None, **headers):
        if isinstance(data, dict):
            data = json.dumps(data, ensure_ascii=False).encode("utf-8")
            headers.setdefault("Content-Type", "application/json; charset=utf-8")
        elif isinstance(data, bytes):
            headers.setdefault("Content-Type", BINARY)
        if self.browser:
            headers.setdefault("Authorization", "Bearer " + self.browser)
        if method == "DELETE" and data is None:
            headers.setdefault("Content-Length", "0")
        conn = http.client.HTTPConnection("localhost", self.relay.server_port, timeout=5)
        try:
            conn.request(method, path, data, headers)
            with conn.getresponse() as result:
                body = result.read()
                self.assertNotIn("Access-Control-Allow-Origin", result.headers)
                self.assertNotIn("Set-Cookie", result.headers)
                self.assertNotIn(self.token, str(result.headers))
                self.assertNotIn(self.token.encode(), body)
                payload = json.loads(body) if result.headers.get_content_type() == "application/json" else None
                return SimpleNamespace(status=result.status, body=body, data=payload, headers=result.headers)
        finally:
            conn.close()

    def pair(self):
        result = self.call("POST", "/v1/pair", {"code": self.relay.code}, Origin=self.origin)
        self.assertEqual(result.status, 200)
        self.browser = result.data["token"]
        self.assertNotEqual(self.browser, self.token)
        self.assertTrue(now_ms() < result.data["expiresAt"] <= now_ms() + TOKEN_LIFETIME)
        return result

    def start_upload(self, size=3):
        self.reply({"id": "up_1", "offset": 0, "token": self.token})
        result = self.call("POST", "/v1/uploads", {"name": "data", "size": size, "mime": BINARY})
        self.assertEqual(result.data, {"id": "up_1", "offset": 0})

    def test_public_files_and_relay_info(self):
        self.assertEqual(set(ASSETS), {"/", "/app.js", "/style.css"})
        for route, (filename, mime) in ASSETS.items():
            result = self.call("GET", route)
            self.assertEqual(result.status, 200)
            self.assertEqual(result.headers["Content-Type"], mime)
            self.assertEqual(result.body, (self.assets / filename).read_bytes())
        self.assertEqual(self.call("GET", "/v1/info").data, {"mode": "relay"})
        self.assertEqual(self.calls, [])

    def test_same_code_concurrent_redemption_only_once(self):
        code = self.relay.code
        self.assertRegex(code, r"^[0-9]{6}$")
        self.assertTrue(now_ms() < self.relay.code_expiry <= now_ms() + CODE_LIFETIME)
        for invalid in (int(code), "１２３４５６", code[1:], code + "0"):
            self.assertEqual(self.call("POST", "/v1/pair", {"code": invalid}).status, 401)
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: self.call("POST", "/v1/pair", {"code": code}), range(2)))
        self.assertEqual(sorted(result.status for result in results), [200, 401])
        self.assertEqual(self.call("POST", "/v1/pair", {"code": code}).status, 401)
        self.assertEqual(self.calls, [])

    def test_code_expires_at_five_minutes(self):
        with patch("pico_relay.now_ms", return_value=self.relay.code_expiry):
            result = self.call("POST", "/v1/pair", {"code": self.relay.code})
        self.assertEqual(result.status, 401)
        self.assertEqual(self.calls, [])

    def test_five_failed_pairings_invalidate_the_code(self):
        code = self.relay.code
        wrong = ("0" if code[0] != "0" else "1") + code[1:]
        for _ in range(4):
            self.assertEqual(self.call("POST", "/v1/pair", {"code": wrong}).status, 401)
        for value in (wrong, code):
            result = self.call("POST", "/v1/pair", {"code": value})
            self.assertEqual(result.status, 429)
            self.assertEqual(set(result.data), {"error"})
            self.assertNotIn(code, result.data["error"])
        self.assertIsNone(self.relay.code)
        self.assertIsNone(self.relay.browser_token)
        self.assertEqual(self.calls, [])

    def test_concurrent_pairing_failures_share_one_limit(self):
        code = self.relay.code
        for invalid in (None, 123456, "１２３４５６"):
            self.assertEqual(self.call("POST", "/v1/pair", {"code": invalid}).status, 401)
        with ThreadPoolExecutor(max_workers=3) as pool:
            results = list(pool.map(lambda _: self.call("POST", "/v1/pair", {"code": ""}), range(3)))
        self.assertEqual(sorted(result.status for result in results), [401, 429, 429])
        self.assertEqual(self.call("POST", "/v1/pair", {"code": code}).status, 429)
        self.assertEqual(self.calls, [])

    def test_missing_wrong_and_expired_browser_token(self):
        message = {"kind": "text", "text": "a"}
        self.assertEqual(self.call("POST", "/v1/messages", message).status, 401)
        self.client.expires_at = now_ms() + 30000
        self.assertEqual(self.pair().data["expiresAt"], self.client.expires_at)
        for auth in ("Bearer " + self.token, "Bearer stale", self.browser, "Bearer " + self.browser + "x"):
            self.assertEqual(self.call("POST", "/v1/messages", message, Authorization=auth).status, 401)
        with patch("pico_relay.now_ms", return_value=self.relay.token_expiry):
            self.assertEqual(self.call("POST", "/v1/messages", message).status, 401)
        self.assertEqual(self.calls, [])

    def test_origin_checks_and_restricted_routes(self):
        code = self.relay.code
        origin = "http://other.invalid"
        self.assertEqual(self.call("POST", "/v1/pair", {"code": code}, Origin=origin).status, 403)
        self.assertGreaterEqual(self.call("OPTIONS", "/v1/pair", Origin=origin).status, 400)
        self.pair()
        for method, path in (("GET", "/v1/outbox"), ("GET", "/v1/outbox/private"),
                             ("DELETE", "/v1/outbox/private"), ("GET", "/v1/uploads/from-host"),
                             ("GET", "/../pico_drop.py"), ("GET", "/index.html"),
                             ("GET", "//v1/info"), ("GET", "http://other.invalid/v1/info"),
                             ("POST", "/v1/messages?url=http://other.invalid"),
                             ("POST", "/v1/uploads/../complete"), ("POST", "/v1/%6dessages"),
                             ("GET", "/v1/pair"), ("DELETE", "/v1/uploads"), ("GET", "/v1/messages")):
            with self.subTest(method=method, path=path):
                result = self.call(method, path, {} if method == "POST" else None)
                self.assertTrue(400 <= result.status < 500)
                self.assertIn("error", result.data)
        self.assertEqual(self.calls, [])

    def test_forward_validated_message_to_fixed_host_only(self):
        self.pair()
        self.reply({"id": "message", "credential": self.token}, **{"X-Secret": self.token})
        message = {"kind": "url", "text": "https://example.invalid/路径"}
        response = self.call("POST", "/v1/messages", dict(message, upstream="http://other.invalid"),
                             Host="other.invalid", Cookie="ignored", **{"X-Forwarded-Host": "other.invalid"})
        self.assertEqual(response.data, {"id": "message"})
        self.assert_requests([("POST", "/v1/messages")])
        call = self.calls[0]
        self.assertNotIn("Cookie", call.headers)
        self.assertNotIn("X-Forwarded-Host", call.headers)
        self.assertEqual(call.headers["Host"], self.url[len("http://"):])
        self.assertEqual(json.loads(call.body), message)

    def test_file_lifecycle_conflict_get_and_complete(self):
        self.pair()
        self.start_upload()
        path = "/v1/uploads/up_1"
        self.reply({"error": self.token, "offset": 0}, 409)
        conflict = self.call("PUT", path + "?offset=1", b"abc")
        self.assertEqual(conflict.status, 409)
        self.assertEqual(conflict.data["offset"], 0)
        self.reply({"offset": 0})
        self.assertEqual(self.call("GET", path).data, {"offset": 0})
        self.reply({"offset": 3})
        self.assertEqual(self.call("PUT", path + "?offset=0", b"abc").data, {"offset": 3})
        digest = hashlib.sha256(b"abc").hexdigest()
        self.reply({"id": "file", "sha256": digest})
        result = self.call("POST", path + "/complete", {"sha256": digest})
        self.assertEqual(result.data, {"id": "file", "sha256": digest})
        self.assertEqual(self.call("GET", path).status, 404)
        self.assert_requests([("POST", "/v1/uploads"), ("PUT", path + "?offset=1"), ("GET", path),
                              ("PUT", path + "?offset=0"), ("POST", path + "/complete")])
        self.assertEqual(self.calls[3].body, b"abc")
        self.assertEqual(self.calls[3].headers["Content-Type"], BINARY)

    def test_abort_and_digest_rejection_release_ownership(self):
        self.pair()
        path = "/v1/uploads/up_1"
        self.start_upload()
        self.reply({"ok": True})
        self.assertEqual(self.call("DELETE", path).data, {"ok": True})
        self.assertEqual(self.call("DELETE", path).status, 404)
        self.start_upload(0)
        self.reply({"error": self.token}, 422)
        self.assertEqual(self.call("POST", path + "/complete", {"sha256": "0" * 64}).status, 422)
        self.assertEqual(self.call("GET", path).status, 404)
        self.assert_requests([("POST", "/v1/uploads"), ("DELETE", path),
                              ("POST", "/v1/uploads"), ("POST", path + "/complete")])

    def test_browser_cancel_converts_empty_json_to_zero_length_delete(self):
        self.pair()
        self.start_upload()
        path = "/v1/uploads/up_1"
        self.assertEqual(self.call("DELETE", path, {}, Authorization="Bearer stale").status, 401)
        self.assertEqual(self.call("DELETE", "/v1/uploads/other", {}).status, 404)
        self.reply({"ok": True})
        result = self.call("DELETE", path, {}, Origin=self.origin, **{"Content-Type": "application/json"})
        self.assertEqual(result.status, 200)
        self.assertEqual(result.data, {"ok": True})
        self.assertEqual(self.call("DELETE", path, {}).status, 404)
        self.assert_requests([("POST", "/v1/uploads"), ("DELETE", path)])
        self.assertEqual(self.calls[-1].body, b"")
        self.assertEqual(self.calls[-1].headers["Content-Length"], "0")

    def test_browser_cancel_rejects_other_bodies_and_can_retry(self):
        self.pair()
        self.start_upload()
        path = "/v1/uploads/up_1"
        for body in (b"[]", b"xx", b'{"other":true}'):
            result = self.call("DELETE", path, body, **{"Content-Type": "application/json"})
            self.assertEqual(result.status, 400)
        self.assertEqual(self.call("DELETE", path, b"{}").status, 415)
        self.reply({"error": self.token}, 503)
        self.assertEqual(self.call("DELETE", path, {}).status, 503)
        self.reply({"ok": True})
        self.assertEqual(self.call("DELETE", path, {}).status, 200)
        self.assert_requests([("POST", "/v1/uploads"), ("DELETE", path), ("DELETE", path)])

    def test_reject_bad_bodies_and_offset_without_forwarding(self):
        self.pair()
        self.start_upload()
        path = "/v1/uploads/up_1"
        for data in ({"kind": "url", "text": "file:///test"}, {"kind": "text", "text": "\n"},
                     {"kind": "text", "text": "界" * (MAX_TEXT // 3 + 1)}, {"kind": "file"}):
            self.assertTrue(400 <= self.call("POST", "/v1/messages", data).status < 500)
        for name in ("../bad", r"..\bad", "..", ""):
            data = {"name": name, "size": 0, "mime": BINARY}
            self.assertEqual(self.call("POST", "/v1/uploads", data).status, 400)
        for query in ("", "?offset=-1", "?offset=0&x=1", "?offset=1?offset=2",
                      "?offset=" + str(MAX_SIZE), "?offset=" + str(MAX_SIZE + 1)):
            self.assertTrue(400 <= self.call("PUT", path + query, b"x").status < 500)
        for digest in ("short", "A" * 64, None):
            self.assertEqual(self.call("POST", path + "/complete", {"sha256": digest}).status, 400)
        put = path + "?offset=0"
        self.assertEqual(self.call("PUT", put, b"").status, 400)
        self.assertEqual(self.call("PUT", put, {}).status, 415)
        self.assertEqual(self.call("PUT", put, b"x", **{"Content-Length": str(CHUNK_SIZE + 1)}).status, 413)
        self.assertEqual(self.call("POST", "/v1/messages", {},
                                   **{"Content-Length": str(MAX_JSON + 1)}).status, 413)
        self.assertEqual(self.call("DELETE", path, b"x").status, 400)
        self.assertEqual(self.call("POST", "/v1/messages", b"[]", **{"Content-Type": "application/json"}).status, 400)
        self.assert_requests([("POST", "/v1/uploads")])

    def test_ambiguous_or_missing_lengths(self):
        self.pair()
        for lengths, transfer, status in (([], False, 411), (["0", "0"], False, 400),
                                           (["0"], True, 400), (["-1"], False, 400)):
            conn = http.client.HTTPConnection("localhost", self.relay.server_port, timeout=5)
            try:
                conn.putrequest("POST", "/v1/messages")
                conn.putheader("Authorization", "Bearer " + self.browser)
                for length in lengths:
                    conn.putheader("Content-Length", length)
                if transfer:
                    conn.putheader("Transfer-Encoding", "chunked")
                conn.endheaders()
                with conn.getresponse() as result:
                    self.assertEqual(result.status, status)
                    result.read()
            finally:
                conn.close()
        self.assertEqual(self.calls, [])

    def test_no_sensitive_errors_logs_or_redirects(self):
        self.pair()
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            for payload, status, expected in (({"error": self.token}, 401, 401),
                                              ({"id": self.token}, 200, 502),
                                              ({"error": self.token}, 302, 502),
                                              (self.token.encode(), 200, 502)):
                self.reply(payload, status, Location=self.url + "/other")
                result = self.call("POST", "/v1/messages", {"kind": "text", "text": "private message"})
                self.assertEqual(result.status, expected)
                self.assertNotIn("Location", result.headers)
                self.assertNotIn(self.browser.encode(), result.body)
            result = self.call("GET", "/v1/info?token=" + self.browser)
            self.assertNotIn(self.browser.encode(), result.body)
        self.assertEqual(out.getvalue() + err.getvalue(), "")
        self.assert_requests([("POST", "/v1/messages")] * 4)

    def test_web_command_loads_pairing_and_binds_ephemeral_port(self):
        self.paired()
        with patch.object(RelayServer, "serve_forever", autospec=True) as serve:
            status, out, _ = self.command("web", "--bind", "localhost", "--port", "0")
            self.assertEqual(status, 0)
            server = serve.call_args[0][0]
            self.assertIn(server.code, out)
            self.assertIn("http://127.0.0.1:%d/" % server.server_port, out)
            self.assertEqual(server.client.token, self.token)
            self.assertEqual(self.calls, [])

    def test_wildcard_listener_displays_the_address_for_the_paired_route(self):
        with RelayServer(("0.0.0.0", 0), self.client, self.assets) as server:
            self.assertEqual(access_url(server), "http://127.0.0.1:%d/" % server.server_port)
