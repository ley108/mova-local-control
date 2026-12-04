#!/bin/bash
# 构建 Android App（需要 JDK 17 + Android SDK 34 + Gradle 8.7）
set -euo pipefail
cd "$(dirname "$0")/../android-app"

if [ -x ./gradlew ]; then
  ./gradlew assembleDebug
else
  gradle assembleDebug
fi

APK=app/build/outputs/apk/debug/app-debug.apk
mkdir -p ../release && cp "$APK" ../release/mova-local-control.apk
ls -la ../release/
