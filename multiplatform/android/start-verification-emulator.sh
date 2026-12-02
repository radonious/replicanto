#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/../.."
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
case "$(uname -m)" in
    x86_64) abi=x86_64 ;;
    arm64) abi=arm64-v8a ;;
    *) exit 1 ;;
esac
image="system-images;android-36;default;$abi"
"$sdk/sdkmanager" "$image"
printf 'no\n' | "$sdk/avdmanager" create avd --name ReplicantoVerification --package "$image" --device pixel_6
log="${RUNNER_TEMP:-/tmp}/replicanto-verification-emulator.log"
ANDROID_I_WANT_MY_TCG=yes "$ANDROID_HOME/emulator/emulator" -avd ReplicantoVerification \
    -no-window -no-audio -no-snapshot -accel off -gpu swiftshader -cores 2 -memory 2048 > "$log" 2>&1 &
emulator_pid=$!
sh ./gradlew --no-daemon -p multiplatform/android assembleDebug
adb="$ANDROID_HOME/platform-tools/adb"
for ((attempt=0; attempt<120; attempt++)); do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
        cat "$log"
        exit 1
    fi
    if [[ $("$adb" -e shell getprop sys.boot_completed 2>/dev/null || true) == 1 ]]; then
        "$adb" -e shell input keyevent 82
        "$adb" -e install multiplatform/android/build/outputs/apk/debug/replicanto-android-note-debug.apk
        exit 0
    fi
    sleep 3
done
cat "$log"
exit 1
