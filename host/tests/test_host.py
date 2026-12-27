import errno
import hashlib
import io
import json
import os
import stat
import subprocess
import sys
import unittest
from unittest.mock import patch

from support import HOST, HostCase
from pico_clipboard import clipboard
from pico_config import load_config, save_config
from pico_drop import safe_name, send_file
from pico_protocol import BINARY, CHUNK_SIZE, MAX_SIZE, MAX_TEXT, DropError, Headset, now_ms


class PairTests(HostCase):
    def test_pipe_config_and_both_script_entry_points(self):
        self.reply({"token": self.token, "expiresAt": 0})
        code = "003712"
        result = self.run_cli("pair", self.url + "/", stdin=code + "\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn(self.token, result.stdout + result.stderr)
        self.assertNotIn(code, result.stdout + result.stderr)
        self.assertEqual(json.loads(self.calls[0].body), {"code": code})
        self.assertEqual(load_config().token, self.token)
        self.assertEqual(load_config().url, self.url)
        self.assertNotIn("code", json.loads(self.config.read_bytes()))
        if os.name != "nt":
            self.assertEqual(stat.S_IMODE(self.config.stat().st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(self.config.parent.stat().st_mode), 0o700)
            self.assertTrue(os.access(str(HOST / "pico-drop"), os.X_OK))
        else:
            self.assertNotIn(self.token, self.config.read_text(encoding="utf-8"))
        self.reply({"id": "item"})
        result = self.run_cli("send", "来自管道", script="pico_drop.py")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_requests([("POST", "/v1/pair"), ("POST", "/v1/messages")])

    def test_tty_and_failed_repair_preserve_config(self):
        self.reply({"token": self.token, "expiresAt": now_ms() + 60000})
        with patch("sys.stdin") as stdin, patch("getpass.getpass", return_value="123456") as prompt:
            stdin.isatty.return_value = True
            self.assertEqual(self.command("pair", self.url)[0], 0)
            prompt.assert_called_once()
        before = self.config.read_bytes()
        self.reply({"error": self.token}, 401)
        with patch("sys.stdin", io.StringIO("123456\n")):
            self.assertEqual(self.command("pair", self.url)[0], 1)
        with patch("os.replace", side_effect=OSError):
            with self.assertRaises(OSError):
                save_config(Headset(self.url, "replacement"))
        self.assertEqual(self.config.read_bytes(), before)
        self.assertEqual(list(self.config.parent.iterdir()), [self.config])

    def test_invalid_codes_origins_and_expired_config(self):
        for code in ("", "12345", "1234567", "１２３４５６", "12345 "):
            with self.subTest(code=code), patch("sys.stdin", io.StringIO(code + "\n")):
                self.assertEqual(self.command("pair", self.url)[0], 1)
        for url in ("localhost", "https://localhost", self.url + "/path",
                    self.url + "?key=x", "http://u@localhost", "http://localhost:65536"):
            with self.assertRaises(DropError):
                Headset(url)
        self.assertEqual(Headset("http://localhost").port, 8765)
        self.assertEqual(Headset("http://[::1]:8123").port, 8123)
        save_config(Headset(self.url, self.token, now_ms() - 1))
        self.assertEqual(self.command("pull")[0], 1)
        self.assertEqual(self.calls, [])

    def test_reject_malformed_token_and_redirect(self):
        for response, status in (({"token": "bad\nvalue", "expiresAt": 0}, 200),
                                 ({"token": self.token, "expiresAt": True}, 200),
                                 ({"error": self.token}, 307)):
            self.reply(response, status, Location=self.url + "/other")
            with patch("sys.stdin", io.StringIO("123456\n")):
                self.assertEqual(self.command("pair", self.url)[0], 1)
        self.assertFalse(self.config.exists())
        self.assert_requests([("POST", "/v1/pair")] * 3)

    @unittest.skipIf(os.name == "nt", "POSIX permissions")
    def test_non_private_config(self):
        self.paired()
        self.config.chmod(0o644)
        with self.assertRaises(DropError):
            load_config()


class SendTests(HostCase):
    def test_chunks_digest_and_offsets(self):
        path = self.root / "分片.unknown-pico-type"
        payload = b"a" * CHUNK_SIZE + b"tail"
        path.write_bytes(payload)
        digest = hashlib.sha256(payload).hexdigest()
        self.paired()
        self.reply({"id": "up", "offset": 0})
        self.reply({"offset": CHUNK_SIZE})
        self.reply({"offset": len(payload)})
        self.reply({"id": "item", "sha256": digest})
        result = self.run_cli("send", str(path))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_requests([
            ("POST", "/v1/uploads"), ("PUT", "/v1/uploads/up?offset=0"),
            ("PUT", "/v1/uploads/up?offset=4194304"), ("POST", "/v1/uploads/up/complete"),
        ])
        self.assertEqual(json.loads(self.calls[0].body),
                         {"name": path.name, "mime": BINARY, "size": len(payload)})
        self.assertEqual(self.calls[1].body, payload[:CHUNK_SIZE])
        self.assertEqual(self.calls[2].body, b"tail")
        self.assertEqual(self.calls[1].headers["Content-Type"], BINARY)
        self.assertEqual(json.loads(self.calls[3].body), {"sha256": digest})

    def test_empty_file_skips_put(self):
        path = self.root / "empty.pdf"
        path.touch()
        digest = hashlib.sha256(b"").hexdigest()
        self.reply({"id": "up", "offset": 0})
        self.reply({"id": "item", "sha256": digest})
        send_file(self.client, path)
        self.assert_requests([("POST", "/v1/uploads"), ("POST", "/v1/uploads/up/complete")])
        self.assertEqual(json.loads(self.calls[1].body), {"sha256": digest})

    def test_bad_offset_or_receipt_aborts(self):
        path = self.root / "data"
        path.write_bytes(b"x")
        for offset, status in ((2, 200), (True, 200), (0, 409), (1, 200)):
            with self.subTest(offset=offset, status=status):
                self.reply({"id": "up", "offset": 0})
                self.reply({"offset": offset}, status)
                if offset == 1 and type(offset) is int:
                    self.reply({"id": "item", "sha256": "0" * 64})
                self.reply({"ok": True})
                with self.assertRaises(DropError):
                    send_file(self.client, path)
                self.assertEqual(self.calls[-1].method, "DELETE")
                self.assertEqual(self.calls[-1].path, "/v1/uploads/up")
                self.assertEqual(self.calls[-1].headers["Content-Length"], "0")
                self.assertFalse(self.upstream.responses)

    def test_text_url_and_clip_never_open_clipboard_path(self):
        self.paired()
        path = self.root / "clipboard-file"
        path.write_bytes(b"content")
        url = "https://example.invalid/a?x=1"
        for value, kind in ((url, "url"), ("空 格", "text"), (str(path), "text")):
            self.reply({"id": "item"})
            if value == str(path):
                with patch("pico_drop.clipboard", return_value=value):
                    self.assertEqual(self.command("clip")[0], 0)
            else:
                self.assertEqual(self.command("send", value)[0], 0)
            self.assertEqual(json.loads(self.calls[-1].body), {"kind": kind, "text": value})
        self.reply({"id": "item"})
        self.assertEqual(self.command("send", "--text", url)[0], 0)
        self.assertEqual(json.loads(self.calls[-1].body)["kind"], "text")
        self.assert_requests([("POST", "/v1/messages")] * 4)

    def test_message_and_number_boundaries(self):
        text = "界" * (MAX_TEXT // 3) + "x"
        self.reply({"id": "item"})
        self.client.message("text", text)
        for kind, value in (("text", text + "x"), ("text", " \n"), ("url", "ftp://host"),
                            ("url", "http://"), ("url", "https://a b"), ("file", "x")):
            with self.assertRaises(DropError):
                self.client.message(kind, value)
        for size in (True, 1.0, -1, MAX_SIZE + 1):
            with self.assertRaises(DropError):
                self.client.start_upload("data", size, BINARY)
        for upload_id in ("..", ".", "a/b", "id?x", "%2e", "bad\n", ""):
            with self.assertRaises(DropError):
                self.client.upload_offset(upload_id)
        self.assert_requests([("POST", "/v1/messages")])

    def test_clipboard_platform_tools_and_fallback(self):
        sample = "多行\n文本"
        for system, command in (("win32", "powershell.exe"), ("darwin", "pbpaste"),
                                ("linux", "wl-paste")):
            with self.subTest(system=system), patch.object(sys, "platform", system), \
                    patch.dict(os.environ, {"WAYLAND_DISPLAY": "test"}), \
                    patch("subprocess.run") as run:
                run.return_value.stdout = sample.encode("utf-8")
                self.assertEqual(clipboard(), sample)
                self.assertEqual(run.call_args[0][0][0], command)
                clipboard(sample)
                self.assertNotIn(sample, " ".join(run.call_args[0][0]))
                self.assertEqual(run.call_args[1]["input"], sample.encode("utf-8"))
        with patch.object(sys, "platform", "linux"), patch.dict(os.environ, {"WAYLAND_DISPLAY": ""}), \
                patch("subprocess.run", side_effect=[FileNotFoundError(),
                      subprocess.CompletedProcess([], 0, b"ok")]) as run:
            self.assertEqual(clipboard(), "ok")
            self.assertEqual(run.call_args[0][0][0], "xsel")

    def test_missing_clipboard_tool_sends_nothing(self):
        self.paired()
        with patch("subprocess.run", side_effect=FileNotFoundError):
            self.assertEqual(self.command("clip")[0], 1)
        self.assertEqual(self.calls, [])


def file_item(payload, name="report.pdf"):
    return {"id": "file-1", "kind": "pdf", "name": name, "size": len(payload),
            "mime": "application/pdf", "sha256": hashlib.sha256(payload).hexdigest()}


class PullTests(HostCase):
    def setUp(self):
        super().setUp()
        self.paired()
        self.directory = self.root / "received"

    def test_verified_file_exists_before_ack_and_never_overwrites(self):
        payload = "资料".encode("utf-8")
        self.directory.mkdir()
        existing = self.directory / "report.pdf"
        existing.write_bytes(b"keep")
        expected = self.directory / "report (1).pdf"
        observed = []

        def ack(_):
            observed.append(expected.read_bytes() if expected.is_file() else None)
            return {"ok": True}

        self.reply({"items": [file_item(payload, "../folder\\..\\report.pdf")]})
        self.reply(payload)
        self.reply(ack)
        result = self.run_cli("pull", "--output", str(self.directory))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(observed, [payload])
        self.assertEqual(existing.read_bytes(), b"keep")
        self.assertEqual(set(self.directory.iterdir()), {existing, expected})
        self.assert_requests([("GET", "/v1/outbox"), ("GET", "/v1/outbox/file-1"),
                              ("DELETE", "/v1/outbox/file-1")])

    def test_safe_names_and_empty_file(self):
        for name in ("../", r"C:\..\NUL.txt", ".profile", "..", "a:b", "CON", "LPT1.pdf",
                     "x\n.txt", "界" * 256 + ".pdf", "../nested/data", r"..\..\data"):
            result = safe_name(name)
            self.assertTrue(result and not result.startswith("."))
            self.assertNotRegex(result, r"[/\\:\n]")
            self.assertLessEqual(len(result.encode("utf-8")), 220)
        self.assertEqual(safe_name("NUL.txt"), "_NUL.txt")
        self.reply({"items": [file_item(b"")]})
        self.reply(b"")
        self.reply({"ok": True})
        self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 0)
        self.assertEqual((self.directory / "report.pdf").read_bytes(), b"")

    @unittest.skipIf(os.name == "nt", "symlink creation can require elevated privileges")
    def test_collision_with_symlink(self):
        self.directory.mkdir()
        outside = self.root / "outside"
        (self.directory / "report.pdf").symlink_to(outside)
        self.reply({"items": [file_item(b"x")]})
        self.reply(b"x")
        self.reply({"ok": True})
        self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 0)
        self.assertFalse(outside.exists())
        self.assertEqual((self.directory / "report (1).pdf").read_bytes(), b"x")

    @unittest.skipIf(os.name == "nt", "Windows uses exclusive rename")
    def test_volume_without_hard_links_preserves_existing_files_and_rolls_back_errors(self):
        self.directory.mkdir()
        original = self.directory / "report.pdf"
        original.write_bytes(b"keep")
        payload = b"x" * (CHUNK_SIZE + 1)
        with patch("os.link", side_effect=OSError(errno.ENOTSUP, "no links")):
            self.reply({"items": [file_item(payload)]})
            self.reply(payload)
            self.reply({"ok": True})
            self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 0)
            self.reply({"items": [file_item(b"second")]})
            self.reply(b"second")
            with patch("shutil.copyfileobj", side_effect=OSError):
                self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 1)
        delivered = self.directory / "report (1).pdf"
        self.assertEqual(original.read_bytes(), b"keep")
        self.assertEqual(delivered.read_bytes(), payload)
        self.assertEqual(set(self.directory.iterdir()), {original, delivered})
        self.assertEqual([c.method for c in self.calls], ["GET", "GET", "DELETE", "GET", "GET"])

    def test_no_ack_or_partial_on_invalid_file(self):
        for data, length in ((b"bad", "3"), (b"x", "3"), (b"abc", None), (b"abc", "4")):
            with self.subTest(data=data, length=length):
                self.reply({"items": [file_item(b"abc")]})
                self.reply(data, **{"Content-Length": length})
                self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 1)
                self.assertEqual(list(self.directory.iterdir()), [])
        self.assert_requests([("GET", "/v1/outbox"), ("GET", "/v1/outbox/file-1")] * 4)

    def test_no_ack_on_write_error_or_invalid_metadata(self):
        self.reply({"items": [file_item(b"x")]})
        self.reply(b"x")
        with patch("os.fsync", side_effect=OSError):
            self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 1)
        self.assertEqual(list(self.directory.iterdir()), [])
        for changes in ({"size": -1}, {"sha256": None}, {"id": ".."}, {"kind": "unknown"}):
            item = file_item(b"x")
            item.update(changes)
            self.reply({"items": [item]})
            self.assertEqual(self.command("pull", "--output", str(self.directory))[0], 1)
        self.assertTrue(all(c.method == "GET" for c in self.calls))
        self.assertFalse(self.upstream.responses)

    def test_text_clipboard_success_and_failure(self):
        text = {"id": "m", "kind": "text", "name": "text", "text": "内容"}
        url = {"id": "u", "kind": "url", "name": "url", "text": "https://example.invalid/"}
        self.reply({"items": [text, url]})
        self.reply({"ok": True})
        self.reply({"ok": True})
        with patch("pico_drop.clipboard") as clip:
            code, out, _ = self.command("pull", "--clipboard")
            self.assertEqual(code, 0)
            self.assertEqual(out.splitlines(), [text["text"], url["text"]])
            self.assertEqual([args[0][0] for args in clip.call_args_list], out.splitlines())
        self.reply({"items": [text]})
        with patch("pico_drop.clipboard", side_effect=DropError("unavailable")):
            self.assertEqual(self.command("pull", "--clipboard")[0], 1)
        self.assert_requests([("GET", "/v1/outbox"), ("DELETE", "/v1/outbox/m"),
                              ("DELETE", "/v1/outbox/u"), ("GET", "/v1/outbox")])
