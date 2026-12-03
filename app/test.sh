#!/bin/bash
# Runs test/…/Checks.java on the JVM: catalog.json, filters and orders, file checks, latest.json, addresses and answers
# of the API — the logic that needs no device. android.jar is on the class path only so that the classes resolve;
# nothing of Android runs.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
JAR="$SDK/platforms/android-35/android.jar"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export PATH="$JAVA_HOME/bin:$PATH"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

P=src/io/github/adyachenko/wallpapers
javac -Xlint:all,-options -Werror -source 8 -target 8 -cp "$JAR" -encoding UTF-8 -d "$OUT" \
    $P/{Json,Urls,Catalog,UpdateManifest,Hashes,Local,Root,Api,Media,Net}.java test/io/github/adyachenko/wallpapers/Checks.java
java -cp "$OUT:$JAR" io.github.adyachenko.wallpapers.Checks test/fixtures
