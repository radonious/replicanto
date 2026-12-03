#!/bin/sh
set -eu

cd "$(dirname "$0")/../../.."
work=$(mktemp -d)
brew install postgresql@17
postgres="$(brew --prefix postgresql@17)/bin"
simulator=$(xcrun simctl list devices available -j | python3 -c '
import json, sys
runtimes = json.load(sys.stdin)["devices"]
for runtime in sorted(runtimes, reverse=True):
    iphones = [device["udid"] for device in runtimes[runtime] if ".iOS-" in runtime and device["name"].startswith("iPhone")]
    if iphones:
        print(iphones[0])
        break
else:
    raise SystemExit("iPhone simulator unavailable")
')
server_pid=
android_started=0
cleanup() {
    if [ "$android_started" = 1 ]; then "$ANDROID_HOME/platform-tools/adb" -e emu kill >/dev/null 2>&1 || true; fi
    if [ -n "$server_pid" ]; then kill "$server_pid" 2>/dev/null || true; fi
    "$postgres/pg_ctl" -D "$work/db" stop >/dev/null 2>&1 || true
    xcrun simctl shutdown "$simulator" >/dev/null 2>&1 || true
    rm -rf "$work"
}
trap cleanup EXIT
xcrun simctl bootstatus "$simulator" -b
app=io.github.radonious.replicanto.note
xcrun simctl install "$simulator" examples/offline-note/build/ios/ReplicantoNote.app
data=$(xcrun simctl get_app_container "$simulator" "$app" data)

check() {
    phase=$1
    xcrun simctl launch "$simulator" "$app" "$phase" >&2
    for attempt in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
        if [ -s "$data/Documents/$phase" ]; then
            cat "$data/Documents/$phase"
            xcrun simctl terminate "$simulator" "$app" >&2
            return
        fi
        sleep 1
    done
    echo "Проверка $phase не завершилась" >&2
    return 1
}

# Первая правка сделана до запуска сервера. Следующая проверка стартует в новом процессе.
test "$(check --check-offline)" = I
if [ "${REPLICANTO_VERIFY_ANDROID:-0}" = 1 ]; then
    xcrun simctl shutdown "$simulator"
    android_started=1
    bash examples/offline-note/android/start-verification-emulator.sh
    python3 examples/offline-note/android/verify-note.py insert
fi
"$postgres/initdb" -D "$work/db" -U replicanto -A trust > "$work/initdb.log"
"$postgres/pg_ctl" -D "$work/db" -l "$work/postgres.log" -o "-h 127.0.0.1 -p 55432" start
"$postgres/createdb" -h 127.0.0.1 -p 55432 -U replicanto replicanto
sh ./gradlew --no-daemon -p examples/offline-note runNoteServer > "$work/server.log" 2>&1 &
server_pid=$!
while ! grep -q '^http://127.0.0.1:8080/note$' "$work/server.log"; do
    if ! kill -0 "$server_pid" 2>/dev/null; then
        cat "$work/server.log"
        exit 1
    fi
    sleep 1
done

desktop() {
    sh ./gradlew --no-daemon -q -p examples/offline-note runDesktopNote --args="$work/desktop" | tail -n 1
}
endpoint=http://127.0.0.1:8080/note
merge_phase=--check-merge
removal_phase=--check-removal
entries=2
android_vm() {
    "$ANDROID_HOME/platform-tools/adb" -e emu avd "$1"
}

check_online() {
    if [ "$android_started" = 1 ]; then
        xcrun simctl bootstatus "$simulator" -b >&2
    fi
    check "$1"
    if [ "$android_started" = 1 ]; then
        xcrun simctl shutdown "$simulator"
    fi
}

if [ "$android_started" = 1 ]; then
    python3 examples/offline-note/android/verify-note.py publish
    stored=
    for attempt in 1 2 3 4 5 6 7 8 9 10; do
        stored=$("$postgres/psql" -h 127.0.0.1 -p 55432 -U replicanto -d replicanto -Atc \
            "select snapshot #>> '{state,entries,0,symbol}' from replicanto_editor_note")
        if [ "$stored" = A ]; then break; fi
        sleep 1
    done
    test "$stored" = A
    android_vm stop
    merge_phase=--check-merge-all
    removal_phase=--check-removal-all
    entries=3
fi
# Desktop вносит локальную правку до первого обмена. Порядок вставок определяется ID реплик.
printf '%s\n' 'insert 0 D' "sync $endpoint" quit | desktop
merged=$(check_online "$merge_phase")
case "$merged" in
    D*) index=0 ;;
    ?D*) index=1 ;;
    ??D*) index=2 ;;
    *) echo "$merged" >&2; exit 1 ;;
esac
test "$(printf '%s\n' "sync $endpoint" quit | desktop)" = "$merged"
if [ "$entries" = 3 ]; then
    android_vm start
    python3 examples/offline-note/android/verify-note.py sync "$merged"
    android_vm stop
fi
remaining=$(printf '%s' "$merged" | tr -d D)
test "$(printf '%s\n' "remove $index $((index + 1))" "sync $endpoint" quit | desktop)" = "$remaining"
test "$(check_online "$removal_phase")" = "$remaining"
if [ "$entries" = 3 ]; then
    android_vm start
    python3 examples/offline-note/android/verify-note.py sync "$remaining"
    echo "Desktop, Android Emulator и iPhone Simulator показали один текст: $remaining"
fi
rows=$("$postgres/psql" -h 127.0.0.1 -p 55432 -U replicanto -d replicanto -Atc \
    "select jsonb_array_length(snapshot->'state'->'entries') || ':' || jsonb_array_length(snapshot->'state'->'removed') from replicanto_editor_note")
test "$rows" = "$entries:1"
echo "iPhone Simulator, Desktop и PostgreSQL подтвердили офлайн-правку, повтор и удаление."
