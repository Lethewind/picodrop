"""User-private PicoDrop configuration and durable file staging."""

import base64
import errno
import os
import stat
import tempfile
from contextlib import contextmanager, suppress
from pathlib import Path

from pico_protocol import MAX_JSON, DropError, Headset, decode_object, encode_json


def config_path():
    override = os.environ.get("PICODROP_CONFIG")
    if override:
        return Path(override).expanduser()
    if os.name == "nt":
        root = os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming"
        return Path(root) / "PicoDrop" / "config.json"
    root = os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
    return Path(root) / "pico-drop" / "config.json"


def windows_protect(data, decrypt=False):
    """Use per-user Windows DPAPI even when the config directory is shared."""
    import ctypes
    from ctypes import wintypes

    class Blob(ctypes.Structure):
        _fields_ = [("size", wintypes.DWORD), ("data", ctypes.c_void_p)]

    buffer = ctypes.create_string_buffer(data)
    source = Blob(len(data), ctypes.addressof(buffer))
    result = Blob()
    api = ctypes.windll.crypt32
    transform = api.CryptUnprotectData if decrypt else api.CryptProtectData
    # CRYPTPROTECT_UI_FORBIDDEN prevents prompts in non-interactive use.
    if not transform(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(result)):
        raise DropError("当前 Windows 用户无法访问配对信息")
    try:
        return ctypes.string_at(result.data, result.size)
    finally:
        ctypes.windll.kernel32.LocalFree(ctypes.c_void_p(result.data))


def sync_directory(directory):
    if os.name != "nt":
        fd = os.open(str(directory), os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(fd)
        except OSError as exc:
            if exc.errno not in (errno.EINVAL, errno.ENOTSUP):
                raise
        finally:
            os.close(fd)


@contextmanager
def staged_file(directory, write):
    # Same filesystem as the destination. mkstemp semantics keep the file private.
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    temp = tempfile.NamedTemporaryFile(dir=str(directory), prefix=".pico-drop-", delete=False)
    path = Path(temp.name)
    try:
        with temp:
            write(temp)
            temp.flush()
            os.fsync(temp.fileno())
        yield path
    finally:
        with suppress(FileNotFoundError):
            path.unlink()


def save_config(client):
    path = config_path()
    data = {"url": client.url, "token": client.token, "expiresAt": client.expires_at}
    if os.name == "nt":
        # Protect the destination together with its token so they cannot be swapped.
        protected = windows_protect(encode_json(data))
        data = {"protected": base64.b64encode(protected).decode("ascii")}
    with staged_file(path.parent, lambda stream: stream.write(encode_json(data))) as temp:
        os.replace(temp, path)
    sync_directory(path.parent)


def load_config():
    path = config_path()
    try:
        with path.open("rb") as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_JSON:
                raise DropError("配置文件无效，请重新配对")
            if os.name != "nt" and (info.st_uid != os.getuid() or info.st_mode & 0o077):
                raise DropError("配置文件权限过宽，请设为仅本人可读写")
            data = decode_object(stream.read(MAX_JSON + 1))
    except FileNotFoundError:
        raise DropError("请先运行 pico-drop pair http://<headset>:8765") from None
    if os.name == "nt":
        try:
            protected = base64.b64decode(data["protected"], validate=True)
            data = decode_object(windows_protect(protected, decrypt=True))
        except (KeyError, ValueError, TypeError):
            raise DropError("配置文件无效，请重新配对") from None
    return Headset.paired(data.get("url"), data)
