#!/bin/sh
set -eu

cd "$(dirname "$0")/.."
sh ../../gradlew --no-daemon linkDebugFrameworkIosSimulatorArm64

frameworks=build/bin/iosSimulatorArm64/debugFramework
app=build/ios/ReplicantoNote.app
mkdir -p "$app/Frameworks"
cp ios/Info.plist "$app/Info.plist"
cp -R "$frameworks/Replicanto.framework" "$app/Frameworks/"
if [ "${REPLICANTO_VERIFY_NOTE:-}" = 1 ]; then
    set -- -D NOTE_VERIFY
else
    set --
fi
xcrun --sdk iphonesimulator swiftc -parse-as-library "$@" \
    -sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" -target arm64-apple-ios17.0-simulator \
    -F "$frameworks" -framework Replicanto -Xlinker -rpath -Xlinker @executable_path/Frameworks \
    ios/ReplicantoNote.swift ios/NoteVerification.swift -o "$app/ReplicantoNote"
codesign --force --sign - "$app/Frameworks/Replicanto.framework"
codesign --force --sign - "$app"
