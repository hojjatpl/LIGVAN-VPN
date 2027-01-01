#!/bin/sh
# Phase 0 pure-JVM tests (ROADMAP-FIXES Phase 0 step 2). Offline:
# compiles the real I18n.java/State.java against test-only Android
# stubs and runs a plain main harness. No Gradle, no network, no APK
# impact (tests/ is outside the app sourceSet).
#
# Usage: tests/jvm/run-tests.sh [--strict-i18n]
#   --strict-i18n  ignore the known-unresolved baseline; the 12
#                  baseline literals make the run red (the finding).
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)

# JDK: explicit JAVA_HOME, then the project toolchain, then PATH.
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
elif [ -x "$REPO_ROOT/toolchain/jdk/bin/javac" ]; then
    JAVAC="$REPO_ROOT/toolchain/jdk/bin/javac"; JAVA="$REPO_ROOT/toolchain/jdk/bin/java"
else
    JAVAC=javac; JAVA=java
fi

BUILD_DIR=$(mktemp -d "${TMPDIR:-/tmp}/ligvan-jvm-tests.XXXXXX")
trap 'rm -rf "$BUILD_DIR"' EXIT INT TERM

# Product sources under test are compiled in place, never copied.
find "$SCRIPT_DIR/stubs" "$SCRIPT_DIR/src" -name '*.java' > "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/I18n.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/State.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/SocksTrace.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/ui/home/GlobeLight.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/NotifPill.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/WarpCache.java" >> "$BUILD_DIR/sources.txt"
echo "$REPO_ROOT/app/src/ir/hojjat/aethervpn/WindscribeProtocolPlan.java" >> "$BUILD_DIR/sources.txt"

"$JAVAC" -encoding UTF-8 -d "$BUILD_DIR/classes" @"$BUILD_DIR/sources.txt"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$BUILD_DIR/classes" \
    ir.hojjat.aethervpn.Phase0Tests "$REPO_ROOT" "$@"
