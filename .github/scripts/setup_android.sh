#!/usr/bin/env bash
set -euo pipefail

# CLI 23 understands the Android 37.0 package IDs; legacy sdkmanager does not.
task_cli_dir=$(mktemp -d "$RUNNER_TEMP/hotupdate-android-cli.XXXXXX")
task_cli_archive="$task_cli_dir/commandline-tools.zip"
curl --fail --location --retry 3 \
  https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip \
  --output "$task_cli_archive"
printf '%s  %s\n' e025545c62a8e64c7559119566a569fb1dec5f60 "$task_cli_archive" | sha1sum --check --status
unzip -q "$task_cli_archive" -d "$task_cli_dir"

export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$RUNNER_TEMP/android-sdk}}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
task_android="$task_cli_dir/cmdline-tools/bin/android"
for task_package in platforms/android-37.0 build-tools/36.0.0 build-tools/37.0.0; do
  "$task_android" --no-metrics --sdk="$ANDROID_HOME" sdk install "$task_package"
done
test -f "$ANDROID_HOME/platforms/android-37.0/android.jar"
test -x "$ANDROID_HOME/build-tools/37.0.0/d8"
printf 'ANDROID_HOME=%s\nANDROID_SDK_ROOT=%s\n' "$ANDROID_HOME" "$ANDROID_HOME" >> "$GITHUB_ENV"
