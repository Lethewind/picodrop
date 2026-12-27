"""PicoDrop v1 client shared by the command line and the upload gateway."""

import hashlib
import http.client
import json
import ntpath
import re
import time
from contextlib import contextmanager
from urllib.parse import urlsplit


DEFAULT_PORT = 8765
CHUNK_SIZE = 4 * 1024 * 1024
MAX_TEXT = 65536
MAX_SIZE = (1 << 63) - 1
MAX_JSON = 1024 * 1024  # Also fits text written entirely as JSON escape sequences.
BINARY = "application/octet-stream"
SEGMENT = r"[A-Za-z0-9._~-]+"
SHA256 = re.compile(r"[0-9a-f]{64}")


class DropError(Exception):
    """Only local, non-sensitive descriptions may cross the CLI/relay boundary."""

    def __init__(self, message, status=400, offset=None):
        super().__init__(message)
        self.status = status
        self.offset = offset


def now_ms():
    return time.time_ns() // 1_000_000


def encode_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def decode_object(raw, status=400):
    try:
        value = json.loads(raw.decode("utf-8"))
    except (ValueError, RecursionError):
        raise DropError("JSON 格式错误", status) from None
    if not isinstance(value, dict):
        raise DropError("需要 JSON 对象", status)
    return value


def is_count(value):
    return type(value) is int and 0 <= value <= MAX_SIZE


def is_segment(value):
    return (isinstance(value, str) and value not in (".", "..")
            and re.fullmatch(SEGMENT, value) is not None)


def valid_code(code):
    return isinstance(code, str) and re.fullmatch(r"[0-9]{6}", code) is not None


def parse_url(url, headset=False):
    if not isinstance(url, str) or re.search(r"[\s\\\x00-\x1f\x7f]", url):
        raise DropError("地址格式错误")
    try:
        parts = urlsplit(url)
        port = parts.port
        host = parts.hostname
    except ValueError:
        raise DropError("地址格式错误") from None
    if not host or parts.scheme not in ("http", "https") or port == 0:
        raise DropError("需要完整的 HTTP 或 HTTPS 地址")
    if headset and (parts.scheme != "http" or parts.path not in ("", "/")
                    or "?" in url or "#" in url or "@" in parts.netloc
                    or parts.netloc.endswith(":")):
        raise DropError("请输入头显根地址 http://<headset>:8765")
    return parts


def check_message(kind, text):
    if kind not in ("text", "url") or not isinstance(text, str) or not text.strip():
        raise DropError("需要非空文本或网址")
    if re.search(r"[\ud800-\udfff]", text):
        raise DropError("文本编码错误")
    if len(text.encode("utf-8")) > MAX_TEXT:
        raise DropError("文本超过 65536 字节", 413)
    if kind == "url":
        parse_url(text)


def check_upload(name, size, mime):
    if (not isinstance(name, str) or not name.strip() or name in (".", "..")
            or ntpath.basename(name) != name or not is_count(size)
            or not isinstance(mime, str) or not mime.strip()
            or re.search(r"[\x00-\x1f\x7f\ud800-\udfff]", name + mime)):
        raise DropError("文件名、长度或类型无效")


def require_segment(value):
    if not is_segment(value):
        raise DropError("头显返回了无效的 ID", 502)
    return value


def response_error(response):
    status = response.status
    if status == 401:
        return DropError("配对码无效或授权已失效，请重新配对", 401)
    if status == 409:
        try:
            offset = decode_object(response.read(MAX_JSON + 1)).get("offset")
        except DropError:
            offset = None
        return DropError("上传偏移不匹配", 409, offset if is_count(offset) else None)
    if status == 422:
        return DropError("文件校验失败", 422)
    if not 400 <= status < 600:
        status = 502
    return DropError("头显请求失败 (HTTP %d)" % status, status)


class Headset:
    def __init__(self, url, token="", expires_at=0):
        parts = parse_url(url, headset=True)
        self.host = parts.hostname
        self.port = parts.port or DEFAULT_PORT
        self.url = "http://" + parts.netloc
        self.token = token
        self.expires_at = expires_at

    @classmethod
    def paired(cls, url, data):
        token = data.get("token")
        expires_at = data.get("expiresAt")
        if (not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9._~+/-]+=*", token)
                or not is_count(expires_at)):
            raise DropError("无效的配对信息，请重新配对")
        client = cls(url, token, expires_at)
        client.check_auth()
        return client

    def check_auth(self):
        if not self.token or (self.expires_at and self.expires_at <= now_ms()):
            raise DropError("授权已失效，请重新配对", 401)

    def pair(self, code):
        if not valid_code(code):
            raise DropError("配对码必须是六位 ASCII 数字")
        return self.paired(self.url, self.request("POST", "/v1/pair", {"code": code}))

    @contextmanager
    def response(self, method, path, body=None):
        # Direct connection to the saved origin. Do not follow redirects or use proxies.
        headers = {"Connection": "close"}
        if path != "/v1/pair":
            self.check_auth()
            headers["Authorization"] = "Bearer " + self.token
        if isinstance(body, dict):
            body = encode_json(body)
            headers["Content-Type"] = "application/json; charset=utf-8"
        elif body is not None:
            headers["Content-Type"] = BINARY
        if method in ("POST", "PUT", "DELETE"):
            headers["Content-Length"] = str(len(body) if body is not None else 0)
        # The receiver re-reads the staged file before acknowledging completion.
        timeout = 600 if path.endswith("/complete") else 30
        connection = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        try:
            connection.request(method, path, body, headers)
            with connection.getresponse() as response:
                if response.status != 200:
                    raise response_error(response)
                yield response
        except (http.client.HTTPException, OSError, UnicodeError):
            raise DropError("与头显通信或文件读写失败", 502) from None
        finally:
            connection.close()

    def request(self, method, path, body=None):
        with self.response(method, path, body) as response:
            # Outbox lists can contain many text entries. Other replies are small.
            if path == "/v1/outbox":
                raw = response.read()
            else:
                raw = response.read(MAX_JSON + 1)
                if len(raw) > MAX_JSON:
                    raise DropError("头显响应过大", 502)
            return decode_object(raw, 502)

    def result_id(self, result):
        item_id = require_segment(result.get("id"))
        if self.token in item_id:
            raise DropError("头显响应无效", 502)
        return item_id

    def message(self, kind, text):
        check_message(kind, text)
        result = self.request("POST", "/v1/messages", {"kind": kind, "text": text})
        return {"id": self.result_id(result)}

    def start_upload(self, name, size, mime):
        check_upload(name, size, mime)
        result = self.request("POST", "/v1/uploads", {"name": name, "size": size, "mime": mime})
        if not is_count(result.get("offset")) or result["offset"] != 0:
            raise DropError("头显返回了错误的起始偏移", 502)
        return {"id": self.result_id(result), "offset": 0}

    def upload_offset(self, upload_id):
        result = self.request("GET", "/v1/uploads/" + require_segment(upload_id))
        if not is_count(result.get("offset")):
            raise DropError("头显返回了无效的偏移", 502)
        return {"offset": result["offset"]}

    def put_chunk(self, upload_id, offset, chunk):
        if not is_count(offset) or not 1 <= len(chunk) <= CHUNK_SIZE or offset + len(chunk) > MAX_SIZE:
            raise DropError("分片大小或偏移无效")
        path = "/v1/uploads/%s?offset=%d" % (require_segment(upload_id), offset)
        result = self.request("PUT", path, chunk)
        if not is_count(result.get("offset")) or result["offset"] != offset + len(chunk):
            raise DropError("头显返回了错误的分片偏移", 502)
        return {"offset": result["offset"]}

    def complete_upload(self, upload_id, digest):
        if not isinstance(digest, str) or not SHA256.fullmatch(digest):
            raise DropError("需要小写 SHA-256 摘要")
        path = "/v1/uploads/%s/complete" % require_segment(upload_id)
        result = self.request("POST", path, {"sha256": digest})
        if result.get("sha256") != digest:
            raise DropError("头显返回的文件摘要不匹配", 502)
        return {"id": self.result_id(result), "sha256": digest}

    def delete(self, path):
        if self.request("DELETE", path).get("ok") is not True:
            raise DropError("头显未确认删除", 502)
        return {"ok": True}

    def abort_upload(self, upload_id):
        return self.delete("/v1/uploads/" + require_segment(upload_id))

    def outbox(self):
        items = self.request("GET", "/v1/outbox").get("items")
        if not isinstance(items, list) or not all(isinstance(item, dict) for item in items):
            raise DropError("头显返回的列表无效", 502)
        return items

    def download(self, item_id, output, size, digest):
        if not is_count(size) or not isinstance(digest, str) or not SHA256.fullmatch(digest):
            raise DropError("缺少有效的文件大小或摘要", 502)
        with self.response("GET", "/v1/outbox/" + require_segment(item_id)) as response:
            if (response.headers.get_all("Content-Length") != [str(size)]
                    or "Transfer-Encoding" in response.headers):
                raise DropError("下载长度不匹配", 502)
            remaining = size
            sha = hashlib.sha256()
            while remaining:
                chunk = response.read(min(CHUNK_SIZE, remaining))
                if not chunk:
                    raise DropError("文件下载中断", 502)
                output.write(chunk)
                sha.update(chunk)
                remaining -= len(chunk)
            if sha.hexdigest() != digest:
                raise DropError("下载文件的 SHA-256 不匹配", 502)

    def acknowledge(self, item_id):
        return self.delete("/v1/outbox/" + require_segment(item_id))
