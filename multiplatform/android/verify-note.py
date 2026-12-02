"""Действия на Android-клиенте общего сценария. Нужен свежий эмулятор."""
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from xml.etree import ElementTree

ADB = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
APP = "io.github.radonious.replicanto.editor.android"
DUMP = "/sdcard/replicanto-note-verification.xml"


def adb(*args):
    return subprocess.check_output((ADB, "-e", *args), text=True, timeout=30)


def nodes():
    adb("shell", "uiautomator", "dump", DUMP)
    source = adb("exec-out", "cat", DUMP)
    return list(ElementTree.fromstring(source).iter("node"))


def tap(text):
    for node in nodes():
        if node.get("text") == text:
            left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
            adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
            return
    raise AssertionError(f"Элемент не найден: {text}")


def expect(text):
    for _ in range(8):
        if any(node.get("text") == text and node.get("class") == "android.widget.TextView" for node in nodes()):
            return
        time.sleep(1)
    raise AssertionError(f"Android не показал {text}")


if sys.argv[1:] == ["insert"]:
    adb("shell", "am", "start", "-W", "-n", f"{APP}/.NoteActivity")
    tap("Текст для вставки")
    adb("shell", "input", "text", "A")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("ВСТАВИТЬ")
    expect("A")
    tap("СИНХРОНИЗИРОВАТЬ")
else:
    action, expected = sys.argv[1:]
    if action != "sync":
        raise ValueError(f"Неизвестная команда {action}")
    tap("СИНХРОНИЗИРОВАТЬ")
    expect(expected)
