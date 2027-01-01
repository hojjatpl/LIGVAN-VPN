#!/usr/bin/env bash
# Fetch the official native cores into app/jniLibs/ (both ABIs):
#   libaether.so            CluvexStudio/Aether v2.5.0 (AGPL-3.0), unmodified
#   libhev-socks5-tunnel.so heiher/hev-socks5-tunnel (MIT), from its AAR
# libproton.so is built from chain/ (see README), not fetched.
set -euo pipefail
cd "$(dirname "$0")/.."
AETHER_VER="v2.5.0"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

for pair in "arm64 arm64-v8a" "armv7 armeabi-v7a"; do
  set -- $pair
  echo "Aether $AETHER_VER android-$1 ..."
  curl -fsSL -o "$TMP/aether-$1.tar.gz" \
    "https://github.com/CluvexStudio/Aether/releases/download/$AETHER_VER/aether-android-$1.tar.gz"
  curl -fsSL -o "$TMP/aether-$1.tar.gz.sha256" \
    "https://github.com/CluvexStudio/Aether/releases/download/$AETHER_VER/aether-android-$1.tar.gz.sha256"
  (cd "$TMP" && sed "s|aether-android-$1.tar.gz|aether-$1.tar.gz|" "aether-$1.tar.gz.sha256" | sha256sum -c -)
  mkdir -p "app/jniLibs/$2"
  tar -xzf "$TMP/aether-$1.tar.gz" -C "$TMP" aether
  cp "$TMP/aether" "app/jniLibs/$2/libaether.so"
  chmod +x "app/jniLibs/$2/libaether.so"
done

echo "hev-socks5-tunnel AAR ..."
# Pinned release asset; verify the checksum after download.
curl -fsSL -o "$TMP/hev.aar" \
  "https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel.aar" || {
  echo "Direct AAR download failed; get hev-socks5-tunnel.aar from" >&2
  echo "https://github.com/heiher/hev-socks5-tunnel/releases and re-run with HEV_AAR=/path" >&2
  [ -n "${HEV_AAR:-}" ] && cp "$HEV_AAR" "$TMP/hev.aar" || exit 1
}
for abi in arm64-v8a armeabi-v7a; do
  mkdir -p "app/jniLibs/$abi"
  unzip -p "$TMP/hev.aar" "jni/$abi/libhev-socks5-tunnel.so" \
    > "app/jniLibs/$abi/libhev-socks5-tunnel.so"
  chmod +x "app/jniLibs/$abi/libhev-socks5-tunnel.so"
done
echo "Cores ready in app/jniLibs/{arm64-v8a,armeabi-v7a}/"
