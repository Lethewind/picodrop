"""Command line entry point for PicoDrop on Python 3.8+."""

import argparse
import errno
import getpass
import hashlib
import itertools
import mimetypes
import ntpath
import os
import re
import shutil
import sys
from contextlib import suppress
from pathlib import Path

from pico_clipboard import clipboard
from pico_config import load_config, save_config, staged_file, sync_directory
from pico_protocol import (
    BINARY, CHUNK_SIZE, DEFAULT_PORT, DropError, Headset, check_message, require_segment,
)


def pair(url):
    client = Headset(url)
    if sys.stdin.isatty():
        code = getpass.getpass("头显六位配对码: ")
    else:
        code = sys.stdin.readline(9).rstrip("\r\n")
    save_config(client.pair(code))
    print("配对成功")


def send_file(client, path):
    if not path.is_file():
        raise DropError("需要可读的普通文件")
    name = ntpath.basename(path.name)
    mime = mimetypes.guess_type(name, strict=False)[0] or BINARY
    with path.open("rb") as stream:
        size = os.fstat(stream.fileno()).st_size
        upload_id = client.start_upload(name, size, mime)["id"]
        try:
            sha = hashlib.sha256()
            offset = 0
            while offset < size:
                chunk = stream.read(min(size - offset, CHUNK_SIZE))
                if not chunk:
                    raise DropError("发送期间文件被截断")
                offset = client.put_chunk(upload_id, offset, chunk)["offset"]
                sha.update(chunk)
            if stream.read(1):
                raise DropError("发送期间文件长度发生变化")
            client.complete_upload(upload_id, sha.hexdigest())
        except BaseException:
            # Also release the partial upload on Ctrl+C. Preserve the original error.
            with suppress(DropError):
                client.abort_upload(upload_id)
            raise


def send_message(client, value, literal=False):
    if not literal and re.fullmatch(r"https?://\S*", value.strip(), re.IGNORECASE):
        client.message("url", value.strip())
    else:
        client.message("text", value)


def send(client, value, force_file=False, literal=False):
    path = Path(value)
    if not literal:
        try:
            exists = path.exists()
        except (OSError, ValueError):
            # Long text and URLs can exceed filesystem path limits.
            exists = False
        if force_file or exists:
            send_file(client, path)
            return
    send_message(client, value, literal)


def safe_name(name):
    if not isinstance(name, str):
        raise DropError("头显返回了无效的文件名")
    # Treat both Windows and POSIX path separators as untrusted on every platform.
    name = ntpath.basename(name)
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069\ud800-\udfff]', "_", name)
    name = name.strip(" .") or "download"
    if re.fullmatch(r"CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[0-9¹²³]",
                    name.split(".")[0].rstrip(), re.IGNORECASE):
        name = "_" + name
    # Leave room for a collision suffix even on filesystems with a 255-byte limit.
    if len(name.encode("utf-8")) > 220:
        stem, suffix = os.path.splitext(name)
        if len(suffix.encode("utf-8")) > 40:
            stem, suffix = name, ""
        name = stem.encode("utf-8")[:180].decode("utf-8", "ignore").rstrip(" .") + suffix
    return name


def publish_exclusive(temp, candidate):
    if os.name == "nt":
        # Windows rename fails if the destination exists.
        os.rename(temp, candidate)
        return
    try:
        os.link(temp, candidate)
        return
    except OSError as exc:
        if exc.errno not in (errno.ENOTSUP, errno.EPERM, errno.ENOSYS):
            raise

    # Removable filesystems such as FAT can lack hard links. Keep exclusive creation.
    fd = os.open(candidate, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    try:
        with os.fdopen(fd, "wb") as output, temp.open("rb") as source:
            shutil.copyfileobj(source, output, CHUNK_SIZE)
            output.flush()
            os.fsync(output.fileno())
    except BaseException:
        candidate.unlink()
        raise


def publish(temp, directory, name):
    stem, suffix = os.path.splitext(name)
    for index in itertools.count():
        candidate = directory / (name if index == 0 else "%s (%d)%s" % (stem, index, suffix))
        try:
            publish_exclusive(temp, candidate)
            return candidate
        except FileExistsError:
            continue


def receive_file(client, item, directory):
    name = safe_name(item.get("name"))

    def write(stream):
        client.download(item["id"], stream, item.get("size"), item.get("sha256"))

    with staged_file(directory, write) as temp:
        destination = publish(temp, directory, name)
    sync_directory(directory)
    return destination


def pull(client, directory, copy=False):
    items = client.outbox()
    if not items:
        print("暂无待取内容")
    for item in items:
        item_id = require_segment(item.get("id"))
        kind = item.get("kind")
        if kind in ("text", "url"):
            text = item.get("text")
            check_message(kind, text)
            if copy:
                clipboard(text)
            print(text, flush=True)
        elif kind in ("cbz", "pdf", "video", "image", "apk", "file"):
            destination = receive_file(client, item, directory)
            print("已保存 " + destination.name, flush=True)
        else:
            raise DropError("头显返回了未知的内容类型")
        client.acknowledge(item_id)


def arguments(argv):
    parser = argparse.ArgumentParser(
        prog="pico-drop", description="在受信任的局域网内通过 HTTP 与头显互传文件、网址和文本。",
        epilog=("用 PICODROP_CONFIG 指定配置文件。默认使用 XDG_CONFIG_HOME 或 ~/.config "
                r"下的 pico-drop/config.json，Windows 使用 %APPDATA%\PicoDrop\config.json。"
                "使用完毕可在头显上撤销授权。"),
    )
    commands = parser.add_subparsers(dest="command", required=True)
    pairing = commands.add_parser("pair", help="读取头显配对码，可从标准输入管道读取")
    pairing.add_argument("url", metavar="http://<headset>:8765")
    sending = commands.add_parser("send", help="发送文件、HTTP(S) 网址或文本")
    sending.add_argument("value", metavar="VALUE")
    mode = sending.add_mutually_exclusive_group()
    mode.add_argument("--file", action="store_true", help="要求 VALUE 是文件路径")
    mode.add_argument("--text", action="store_true", help="始终按原文发送")
    commands.add_parser(
        "clip", help="发送剪贴板中的文本或网址",
        description=("读取系统剪贴板。Windows 使用 PowerShell，macOS 使用 pbpaste，"
                     "Linux 使用 wl-paste、xclip 或 xsel。"),
    )
    pulling = commands.add_parser("pull", help="取回头显明确发回的内容")
    pulling.add_argument("--output", type=Path, default=Path("."), metavar="DIR",
                         help="文件保存目录，默认当前目录，重名时自动改名")
    pulling.add_argument("--clipboard", "--clip", action="store_true",
                         help="同时把取回的文本或网址写入剪贴板")
    web = commands.add_parser("web", help="启动手机上传中继")
    web.add_argument("--bind", default="0.0.0.0", metavar="HOST", help="监听地址，默认所有 IPv4 接口")
    web.add_argument("--port", type=int, default=DEFAULT_PORT, help="监听端口，默认 8765")
    args = parser.parse_args(argv)
    if args.command == "web" and not 0 <= args.port <= 65535:
        parser.error("端口需在 0 到 65535 之间")
    return args


def main(argv=None):
    args = arguments(argv)
    try:
        if args.command == "pair":
            pair(args.url)
            return 0
        client = load_config()
        if args.command == "send":
            send(client, args.value, args.file, args.text)
            print("已发送")
        elif args.command == "clip":
            send_message(client, clipboard())
            print("已发送剪贴板内容")
        elif args.command == "pull":
            pull(client, args.output, args.clipboard)
        elif args.command == "web":
            from pico_relay import serve
            serve(client, args.bind, args.port)
        return 0
    except DropError as exc:
        print("pico-drop: %s" % exc, file=sys.stderr)
    except (OSError, EOFError, UnicodeError, RuntimeError):
        print("pico-drop: 请检查文件权限、输入输出和网络设置", file=sys.stderr)
    except KeyboardInterrupt:
        return 130
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
