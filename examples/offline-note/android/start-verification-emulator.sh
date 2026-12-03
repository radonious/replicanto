#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/../../.."
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
case "$(uname -m)" in
    x86_64) abi=x86_64 ;;
    arm64) abi=arm64-v8a ;;
    *) exit 1 ;;
esac
image="system-images;android-33;default;$abi"
"$sdk/sdkmanager" "$image"
printf 'no\n' | "$sdk/avdmanager" create avd --name ReplicantoVerification --package "$image" --device pixel_6
sh ./gradlew --no-daemon -p examples/offline-note/android assembleDebug assembleDebugAndroidTest
log="${RUNNER_TEMP:-/tmp}/replicanto-verification-emulator.log"
emulator="$ANDROID_HOME/emulator/emulator"
"$emulator" -accel-check || true
ANDROID_I_WANT_MY_TCG=yes "$emulator" -avd ReplicantoVerification \
    -no-window -no-audio -no-snapshot -no-boot-anim -accel auto -gpu swiftshader \
    -feature -Vulkan -cores 4 -memory 2048 > "$log" 2>&1 &
emulator_pid=$!
trap 'tail -80 "$log"' ERR
python3 - "$emulator_pid" <<'PYTHON'
import os
from pathlib import Path
import subprocess
import sys
import time

pid = int(sys.argv[1])
adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
deadline = time.monotonic() + 720
while time.monotonic() < deadline:
    os.kill(pid, 0)
    try:
        boot = subprocess.run([adb, "-e", "shell", "getprop", "sys.boot_completed"],
                              capture_output=True, text=True, timeout=5)
        if boot.stdout.strip() == "1":
            ready = subprocess.run([adb, "-e", "shell", "service", "check", "activity"],
                                   capture_output=True, text=True, timeout=5)
            if "found" in ready.stdout and "not found" not in ready.stdout:
                break
    except subprocess.TimeoutExpired:
        pass
    time.sleep(3)
else:
    raise SystemExit("Android emulator did not boot in twelve minutes")

subprocess.run([adb, "-e", "shell", "input", "keyevent", "82"], check=True, timeout=30)
subprocess.run([adb, "-e", "install", "examples/offline-note/android/build/outputs/apk/debug/replicanto-android-note-debug.apk"],
               check=True, timeout=90)
subprocess.run([adb, "-e", "install", "examples/offline-note/android/build/outputs/apk/androidTest/debug/replicanto-android-note-debug-androidTest.apk"],
               check=True, timeout=90)
PYTHON
