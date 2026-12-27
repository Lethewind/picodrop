"""Clipboard text via the operating system's native tools."""

import os
import subprocess
import sys

from pico_protocol import DropError


def clipboard_commands(writing):
    if sys.platform == "win32":
        setup = "$ErrorActionPreference='Stop';"
        if writing:
            script = ("[Console]::InputEncoding = [Text.UTF8Encoding]::new($false);"
                      "Set-Clipboard -Value ([Console]::In.ReadToEnd())")
        else:
            script = ("[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false);"
                      "[Console]::Write((Get-Clipboard -Raw))")
        return [["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", setup + script]]
    if sys.platform == "darwin":
        return [["pbcopy" if writing else "pbpaste"]]
    wayland = ["wl-copy"] if writing else ["wl-paste", "--no-newline"]
    x11 = [
        ["xclip", "-selection", "clipboard", "-in" if writing else "-out"],
        ["xsel", "--clipboard", "--input" if writing else "--output"],
    ]
    return [wayland] + x11 if os.environ.get("WAYLAND_DISPLAY") else x11 + [wayland]


def clipboard(text=None):
    writing = text is not None
    for command in clipboard_commands(writing):
        try:
            result = subprocess.run(
                command, input=text.encode("utf-8") if writing else None,
                stdin=None if writing else subprocess.DEVNULL,
                stdout=subprocess.DEVNULL if writing else subprocess.PIPE,
                stderr=subprocess.DEVNULL, check=True, timeout=10,
            )
            if not writing:
                return result.stdout.decode("utf-8")
            return
        except (OSError, subprocess.SubprocessError, UnicodeError):
            continue
    raise DropError("无法访问剪贴板，请检查系统剪贴板工具及桌面会话")
