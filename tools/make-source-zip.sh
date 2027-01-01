#!/usr/bin/env bash
# H-01 allowlist source zip: only listed paths, never keystore/APK/
# toolchain/research. Usage: tools/make-source-zip.sh <version>
set -euo pipefail
cd "$(dirname "$0")/.."
VER="${1:?version like 1.88}"
OUT="LIGVAN-VPN-v${VER}-source.zip"
rm -f "$OUT"
python3 - "$OUT" <<'PY'
import os, sys, zipfile
out = sys.argv[1]
roots = ["app/src", "app/res", "app/assets", "app/libs",
         "app/AndroidManifest.xml", "app/build.gradle.kts",
         "app/README.md", "chain", "tests", "tools", "baseline",
         "build.gradle.kts", "settings.gradle.kts",
         "gradle.properties", "gradlew", "gradlew.bat", "gradle",
         "ROADMAP-FIXES.md", "BUILDING-LIGVAN.md",
         "COMPOSE_MIGRATION_PLAN.md", "debug.md", ".gitignore"]
skip_dirs = {"build", ".gradle", "__pycache__"}
skip_suffix = (".apk", ".idsig", ".keystore", ".jks", ".so", ".zip")
count = 0
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for root in roots:
        if os.path.isfile(root):
            z.write(root); count += 1; continue
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if d not in skip_dirs]
            for fn in filenames:
                if fn.endswith(skip_suffix):
                    continue
                p = os.path.join(dirpath, fn)
                z.write(p); count += 1
print(f"{out}: {count} files")
PY
tools/prezip-check.sh "$(ls -t LIGVAN-VPN-*.apk | head -1)" "$OUT" | tail -8
