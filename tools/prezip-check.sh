#!/usr/bin/env bash
# Phase 0 step 4 (ROADMAP-FIXES.md): pre-zip / pre-delivery gate.
#
# Usage:
#   tools/prezip-check.sh [APK] [SOURCE_ZIP]
#   SKIP_GO=1 tools/prezip-check.sh LIGVAN-VPN-vX.Y-arm64.apk LIGVAN-VPN-vX.Y-source.zip
#
# With no APK argument the newest LIGVAN-VPN-*.apk in the repo root
# is used and named in the output; pass paths explicitly for a
# release so there is no doubt what was checked. SOURCE_ZIP is
# optional but a source delivery without it is reported as SKIP,
# not PASS.
#
# Checks: go vet, go test ./..., go test -race on probe/relay
# tests (chain/ is a single main package, so "probe packages" =
# probe/relay/fake-exit test selection), APK duplicate zip entries
# (the v1.69 duplicate-dex install failure), zipalign, apksigner
# verify, and a secret scan of APK + source zip (entry names and
# private-key markers; filenames only are ever printed, never
# contents or values).
#
# Exit code is nonzero if any check FAILs. A missing tool is a
# FAIL, not a silent pass: this gate exists so "checked" means
# checked. It changes nothing on disk.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 2

APK="${1:-}"
SRCZIP="${2:-}"
if [ -z "$APK" ]; then
  APK="$(ls -t LIGVAN-VPN-*.apk 2>/dev/null | head -n 1)"
  echo "APK not given; newest in repo root: ${APK:-<none>}"
fi

FAILURES=0
pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1"; FAILURES=$((FAILURES + 1)); }
skip() { echo "SKIP  $1"; }

# --- toolchain resolution (bundled first, PATH fallback) ---
GO=""
if [ -x "$ROOT/toolchain/go/bin/go" ]; then GO="$ROOT/toolchain/go/bin/go";
elif command -v go >/dev/null 2>&1; then GO="$(command -v go)"; fi

find_sdk_tool() {
  local name="$1" p
  for p in "$ROOT"/toolchain/sdk/build-tools/*/"$name"; do
    [ -x "$p" ] && { echo "$p"; return; }
  done
  command -v "$name" 2>/dev/null || true
}
ZIPALIGN="$(find_sdk_tool zipalign)"
APKSIGNER="$(find_sdk_tool apksigner)"
# apksigner is a shell wrapper that execs bare `java` from PATH
# (it ignores JAVA_HOME), so put the bundled JDK on PATH.
if [ -x "$ROOT/toolchain/jdk/bin/java" ]; then
  PATH="$ROOT/toolchain/jdk/bin:$PATH"
  export PATH
fi

# --- Go checks ---
if [ "${SKIP_GO:-0}" = "1" ]; then
  skip "go vet/test/race (SKIP_GO=1)"
elif [ -z "$GO" ]; then
  fail "go toolchain not found (toolchain/go/bin/go or PATH)"
else
  echo "go: $GO ($("$GO" version 2>/dev/null))"
  if (cd chain && GOPROXY=off "$GO" vet ./...); then
    pass "go vet ./..."
  else
    fail "go vet ./..."
  fi
  if (cd chain && GOPROXY=off "$GO" test ./...); then
    pass "go test ./..."
  else
    fail "go test ./..."
  fi
  # Full-package race run (chain/ is one main package; this covers
  # the probe/relay packages ROADMAP step 4 names). One explicit,
  # documented exclusion: TestWSProbeAllSlowSuccessWithHangingCandidate
  # is red under -race on current code (Phase 0 part B finding,
  # 2026-12-25): wsProbeAll returns on grace while the hanging
  # candidate goroutine still reads the wsProbeOneFn test hook, and
  # the test's defer restores it concurrently. Production never
  # reassigns that hook, but the goroutine outliving its caller is
  # real. Phase 5 (Windscribe) owns the fix and removing this skip;
  # until then the exclusion is printed, never silent.
  if (cd chain && GOPROXY=off "$GO" test -race -count=1 ./...); then
    pass "go test -race ./..."
  else
    fail "go test -race ./..."
  fi
fi

# --- APK checks ---
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  fail "APK not found: ${APK:-<none>}"
else
  case "$APK" in
    *.apk) pass "APK filename carries .apk: $APK" ;;
    *) fail "APK filename must end in .apk: $APK" ;;
  esac

  # Duplicate zip entries / dex inventory. v1.69 shipped 94
  # duplicate classes and would not install; duplicate entry names
  # in the APK zip are the cheap, exact signal for that class.
  if command -v python3 >/dev/null 2>&1; then
    if python3 - "$APK" <<'PYEOF'
import collections, sys, zipfile
path = sys.argv[1]
try:
    names = zipfile.ZipFile(path).namelist()
except Exception as e:
    print(f"cannot read zip: {e}"); sys.exit(1)
dupes = [n for n, c in collections.Counter(names).items() if c > 1]
dex = sorted(n for n in names if n.endswith(".dex"))
print(f"entries={len(names)} dex={dex}")
if not dex:
    print("no classes*.dex in APK"); sys.exit(1)
if dupes:
    print("duplicate entries: " + ", ".join(sorted(dupes)[:20])); sys.exit(1)
PYEOF
    then pass "APK duplicate-entry / dex check"
    else fail "APK duplicate-entry / dex check"; fi
  else
    fail "python3 not found (duplicate-entry check cannot run)"
  fi

  if [ -z "$ZIPALIGN" ]; then
    fail "zipalign not found (toolchain/sdk/build-tools/*/zipalign or PATH)"
  elif "$ZIPALIGN" -c 4 "$APK" >/dev/null 2>&1; then
    pass "zipalign -c 4"
  else
    fail "zipalign -c 4"
    "$ZIPALIGN" -c -v 4 "$APK" 2>&1 | tail -n 5
  fi

  if [ -z "$APKSIGNER" ]; then
    fail "apksigner not found (toolchain/sdk/build-tools/*/apksigner or PATH)"
  elif "$APKSIGNER" verify "$APK" >/dev/null 2>&1; then
    pass "apksigner verify"
    # Cert digest only (public identity, not a secret): lets the
    # release be compared against the installed build's signer.
    "$APKSIGNER" verify --print-certs "$APK" 2>/dev/null \
      | grep -i 'certificate SHA-256 digest' | head -n 1 || true
  else
    fail "apksigner verify"
  fi
fi

# --- secret scan (APK + source zip) ---
# Entry-name patterns plus a private-key marker scan of entry
# contents. Only offending filenames are printed. Public CA certs
# shipped on purpose (chain/fastlyroot.pem, chain/vpn_ca.pem,
# chain/mozroots.pem public Mozilla root bundle) are
# allowlisted by exact basename; any other .pem is flagged for a
# human look, not auto-condemned as a leak.
secret_scan() {
  local archive="$1" label="$2"
  if ! command -v python3 >/dev/null 2>&1; then
    fail "$label secret scan (python3 not found)"; return
  fi
  if python3 - "$archive" <<'PYEOF'
import re, sys, zipfile
path = sys.argv[1]
try:
    z = zipfile.ZipFile(path)
except Exception as e:
    print(f"cannot read zip: {e}"); sys.exit(1)
allow_pem = {"fastlyroot.pem", "vpn_ca.pem", "mozroots.pem"}
name_re = re.compile(
    r"(keystore|\.jks$|\.key$|id_rsa|id_ed25519|(^|[/_.\-])\.env($|[/_.\-])"
    r"|(^|[/_.\-])secret([/_.\-]|$)|(^|[/_.\-])token([/_.\-]|$)"
    r"|\.idsig$|proton-state\.json$|ws-cache.*\.json$)",
    re.IGNORECASE)
bad = []
for info in z.infolist():
    name = info.filename
    base = name.rsplit("/", 1)[-1]
    if name_re.search(name):
        bad.append(name + " (name pattern)")
        continue
    if base.lower().endswith(".pem") and base not in allow_pem:
        bad.append(name + " (non-allowlisted .pem, human check)")
        continue
    if info.file_size > 32 * 1024 * 1024:
        continue
    try:
        data = z.read(info)
    except Exception:
        continue
    if b"PRIVATE KEY" + b"-----" in data:
        bad.append(name + " (private-key marker in contents)")
if bad:
    print("flagged entries (filenames only):")
    for b in sorted(bad)[:30]:
        print("  " + b)
    sys.exit(1)
print(f"scanned {len(z.infolist())} entries, nothing flagged")
PYEOF
  then pass "$label secret scan"
  else fail "$label secret scan"; fi
}

if [ -n "$APK" ] && [ -f "$APK" ]; then
  secret_scan "$APK" "APK"
fi
if [ -z "$SRCZIP" ]; then
  skip "source-zip secret scan (no SOURCE_ZIP argument)"
elif [ ! -f "$SRCZIP" ]; then
  fail "source zip not found: $SRCZIP"
else
  secret_scan "$SRCZIP" "source zip"
fi

echo "----"
if [ "$FAILURES" -eq 0 ]; then
  echo "PREZIP: PASS"
else
  echo "PREZIP: FAIL ($FAILURES check(s) failed)"
fi
exit "$FAILURES"
