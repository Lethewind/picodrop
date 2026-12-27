"""Same-origin browser uploads to a single, previously paired headset."""

import re
import secrets
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from pico_protocol import (
    BINARY, CHUNK_SIZE, MAX_JSON, SEGMENT, DropError, decode_object, encode_json,
    is_count, is_segment, now_ms, valid_code,
)


WEB_DIR = Path(__file__).with_name("web")
ASSETS = {
    "/": ("index.html", "text/html; charset=utf-8"),
    "/app.js": ("app.js", "text/javascript; charset=utf-8"),
    "/style.css": ("style.css", "text/css; charset=utf-8"),
}
UPLOAD = re.compile(r"/v1/uploads/(" + SEGMENT + r")(?:(/complete)|\?offset=([0-9]+))?")
CODE_LIFETIME = 5 * 60 * 1000
MAX_PAIR_FAILURES = 5
TOKEN_LIFETIME = 24 * 60 * 60 * 1000


class RelayServer(ThreadingHTTPServer):
    def __init__(self, address, client, web_dir=WEB_DIR):
        self.client = client
        self.web_dir = web_dir
        self.lock = threading.Lock()
        self.code = "%06d" % secrets.randbelow(1_000_000)
        self.code_expiry = now_ms() + CODE_LIFETIME
        self.pair_failures = 0
        self.browser_token = None
        self.token_expiry = 0
        self.uploads = set()
        if ":" in address[0]:
            self.address_family = socket.AF_INET6
        super().__init__(address, RelayHandler)

    def pair(self, code):
        with self.lock:
            now = now_ms()
            if now >= self.code_expiry or self.browser_token is not None:
                raise DropError("配对码无效或已过期", 401)
            # All clients share the same attempt budget for this one-time code.
            if self.code is not None and (not valid_code(code) or not secrets.compare_digest(self.code, code)):
                self.pair_failures += 1
                if self.pair_failures < MAX_PAIR_FAILURES:
                    raise DropError("配对码无效或已过期", 401)
                self.code = None
            if self.code is None:
                raise DropError("配对失败次数已达上限，请在主机重启中继获取新码", 429)
            self.client.check_auth()
            self.code = None
            self.browser_token = secrets.token_urlsafe(32)
            self.token_expiry = now + TOKEN_LIFETIME
            if self.client.expires_at:
                self.token_expiry = min(self.token_expiry, self.client.expires_at)
            return {"token": self.browser_token, "expiresAt": self.token_expiry}

    def authorize(self, headers):
        values = headers.get_all("Authorization", [])
        with self.lock:
            if (len(values) != 1 or not values[0].isascii() or not self.browser_token
                    or now_ms() >= self.token_expiry
                    or not secrets.compare_digest(values[0], "Bearer " + self.browser_token)):
                raise DropError("需要有效的浏览器授权", 401)

    def handle_error(self, request, client_address):
        # Never log requests, peer addresses or exception details.
        pass


class RelayHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "PicoDrop"
    sys_version = ""
    timeout = 30

    def log_message(self, format, *args):
        pass

    def reply(self, status, body, content_type="application/json; charset=utf-8"):
        self.close_connection = True
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Connection", "close")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def send_error(self, code, message=None, explain=None):
        # The default handler echoes the request target in HTML error pages.
        self.reply(code, encode_json({"error": "不支持的请求"}))

    def check_request(self):
        if self.requestline.split()[1] != self.path or not self.path.startswith("/"):
            raise DropError("请求路径无效")
        hosts = self.headers.get_all("Host", [])
        origins = self.headers.get_all("Origin", [])
        if len(hosts) != 1 or not hosts[0]:
            raise DropError("需要唯一的 Host")
        if origins and (len(origins) != 1 or origins[0].lower() != "http://" + hosts[0].lower()):
            raise DropError("仅支持同源请求", 403)
        lengths = self.headers.get_all("Content-Length", [])
        if "Transfer-Encoding" in self.headers or len(lengths) > 1:
            raise DropError("请求长度不明确")
        if not lengths and self.command != "GET":
            raise DropError("需要 Content-Length", 411)
        if lengths and not re.fullmatch(r"[0-9]{1,19}", lengths[0]):
            raise DropError("请求长度无效")
        self.length = int(lengths[0]) if lengths else 0
        if self.command == "GET" and self.length:
            raise DropError("请求体应为空")

    def read_body(self, media_type, limit):
        if self.length > limit:
            raise DropError("请求体过大", 413)
        if not self.length:
            raise DropError("请求体为空")
        if self.headers.get_content_type() != media_type:
            raise DropError("请求类型无效", 415)
        raw = self.rfile.read(self.length)
        if len(raw) != self.length:
            raise DropError("请求体被截断")
        return raw

    def metadata(self):
        return decode_object(self.read_body("application/json", MAX_JSON))

    def forward(self):
        server = self.server
        client = server.client
        if self.command == "POST" and self.path == "/v1/messages":
            data = self.metadata()
            return client.message(data.get("kind"), data.get("text"))
        if self.command == "POST" and self.path == "/v1/uploads":
            data = self.metadata()
            result = client.start_upload(data.get("name"), data.get("size"), data.get("mime"))
            with server.lock:
                server.uploads.add(result["id"])
            return result

        match = UPLOAD.fullmatch(self.path)
        if not match:
            raise DropError("无此接口", 404)
        upload_id, complete, offset = match.groups()
        # The host's own uploads share its headset token, but are outside this session.
        with server.lock:
            if not is_segment(upload_id) or upload_id not in server.uploads:
                raise DropError("上传不存在", 404)
        if complete and self.command == "POST":
            try:
                result = client.complete_upload(upload_id, self.metadata().get("sha256"))
            except DropError as exc:
                if exc.status in (404, 422):
                    with server.lock:
                        server.uploads.discard(upload_id)
                raise
        elif offset is not None and self.command == "PUT":
            if len(offset) > 19 or not is_count(int(offset)):
                raise DropError("分片偏移无效")
            return client.put_chunk(upload_id, int(offset), self.read_body(BINARY, CHUNK_SIZE))
        elif not complete and offset is None and self.command == "GET":
            return client.upload_offset(upload_id)
        elif not complete and offset is None and self.command == "DELETE":
            # The browser sends {} so fetch includes Content-Length. The headset gets an empty body.
            if self.length and (self.length != 2 or self.read_body("application/json", 2) != b"{}"):
                raise DropError("取消上传只接受空请求体或空 JSON 对象")
            result = client.abort_upload(upload_id)
        else:
            raise DropError("无此接口", 404)
        with server.lock:
            server.uploads.discard(upload_id)
        return result

    def dispatch(self):
        self.close_connection = True
        try:
            self.check_request()
            if self.command == "GET" and self.path in ASSETS:
                filename, content_type = ASSETS[self.path]
                path = self.server.web_dir / filename
                if not path.is_file() or path.is_symlink():
                    raise DropError("页面资源不可用", 404)
                try:
                    body = path.read_bytes()
                except OSError:
                    raise DropError("页面资源读取失败", 500) from None
                self.reply(200, body, content_type)
                return
            if self.command == "GET" and self.path == "/v1/info":
                result = {"mode": "relay"}
            elif self.command == "POST" and self.path == "/v1/pair":
                result = self.server.pair(self.metadata().get("code"))
            else:
                self.server.authorize(self.headers)
                result = self.forward()
            self.reply(200, encode_json(result))
        except DropError as exc:
            result = {"error": str(exc)}
            if exc.status == 409 and exc.offset is not None:
                result["offset"] = exc.offset
            self.reply(exc.status, encode_json(result))

    do_GET = do_POST = do_PUT = do_DELETE = dispatch


def access_url(server):
    address, port = server.server_address[:2]
    if address in ("0.0.0.0", "::"):
        # Let the OS pick the interface used to reach this headset without sending any packets.
        try:
            with socket.socket(server.address_family, socket.SOCK_DGRAM) as route:
                route.connect((server.client.host, server.client.port))
                address = route.getsockname()[0]
        except OSError:
            address = socket.gethostname()
    if ":" in address:
        address = "[" + address + "]"
    return "http://%s:%d/" % (address, port)


def serve(client, bind, port):
    with RelayServer((bind, port), client) as server:
        print("在受信任的局域网内访问 " + access_url(server))
        print("手机一次性配对码 %s（5 分钟有效，输错 %d 次后请重启中继），按 Ctrl+C 关闭中继"
              % (server.code, MAX_PAIR_FAILURES), flush=True)
        server.serve_forever()
