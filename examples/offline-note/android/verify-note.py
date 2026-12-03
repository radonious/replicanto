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
    return subprocess.check_output((ADB, "-e", *args), text=True, timeout=120)


def nodes():
    adb("shell", "rm", "-f", DUMP)
    if "dumped to" not in adb("shell", "uiautomator", "dump", DUMP):
        return []
    return list(ElementTree.fromstring(adb("exec-out", "cat", DUMP)).iter("node"))


def find(text, class_name=None):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        screen = nodes()
        blocked = next((node for node in screen if node.get("text") == "Wait"
                        and node.get("class") == "android.widget.Button"), None)
        if blocked is not None:
            touch(blocked)
        else:
            for node in screen:
                if node.get("text") == text and (class_name is None or node.get("class") == class_name):
                    return node
        time.sleep(1)
    focus = adb("shell", "dumpsys", "window", "windows")
    current = next((line.strip() for line in focus.splitlines() if "mCurrentFocus" in line), "")
    raise AssertionError(f"Android не показал {text}. {current}")


def touch(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def tap(text):
    touch(find(text))


def expect(text):
    find(text, "android.widget.TextView")


def launch():
    adb("shell", "am", "start", "-n", f"{APP}/.NoteActivity")


if sys.argv[1:] == ["insert"]:
    launch()
    tap("Текст для вставки")
    adb("shell", "input", "text", "A")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("ВСТАВИТЬ")
    expect("A")
elif sys.argv[1:] == ["publish"]:
    adb("shell", "am", "force-stop", APP)
    launch()
    expect("A")
    tap("СИНХРОНИЗИРОВАТЬ")
else:
    action, expected = sys.argv[1:]
    if action != "sync":
        raise ValueError(f"Неизвестная команда {action}")
    tap("СИНХРОНИЗИРОВАТЬ")
    expect(expected)
