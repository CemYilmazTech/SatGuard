#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
# Android accepts both flat and package-matched source directories.
for guard in RfGuard IntegrityGuard; do
    matches=$(find "$root/android/app/src/main" -type f -name "$guard.java")
    if [ "$(printf '%s\n' "$matches" | awk 'NF {n++} END {print n+0}')" != 1 ]; then
        echo "Expected one $guard.java under android/app/src/main" >&2
        exit 1
    fi
    javac -d "$classes" "$matches"
done
javac -cp "$classes" -d "$classes" "$root/validation/DetectionScenarios.java"
java -cp "$classes" DetectionScenarios
