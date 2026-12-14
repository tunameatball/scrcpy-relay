#!/bin/sh
# Fetch the official scrcpy-server (Genymobile/scrcpy, Apache-2.0) and verify its SHA-256.
# The relay embeds this file with go:embed, so run this once before `go build` / `go test`.
#
#   relay/scripts/fetch-scrcpy-server.sh                 # download from the GitHub release
#   SCRCPY_SERVER_SRC=/path/to/scrcpy-server-v5.0.1 \
#     relay/scripts/fetch-scrcpy-server.sh               # copy a file you already have (still verified)
#
# The version and hash must match internal/scrcpy/scrcpy.go (scrcpyVersion, JarSHA).
set -eu

VERSION="5.0.1"
SHA256="764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536"
URL="https://github.com/Genymobile/scrcpy/releases/download/v${VERSION}/scrcpy-server-v${VERSION}"

dir=$(CDPATH= cd -- "$(dirname -- "$0")/../internal/scrcpy" && pwd)
out="$dir/scrcpy-server-v${VERSION}"
tmp="$out.tmp.$$"
trap 'rm -f "$tmp"' EXIT

sha256() {
	if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
	else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

if [ -f "$out" ] && [ "$(sha256 "$out")" = "$SHA256" ]; then
	echo "ok: $out (already present)"
	exit 0
fi

if [ -n "${SCRCPY_SERVER_SRC:-}" ]; then
	cp "$SCRCPY_SERVER_SRC" "$tmp"
elif command -v curl >/dev/null 2>&1; then
	curl -fsSL -o "$tmp" "$URL"
else
	wget -q -O "$tmp" "$URL"
fi

got=$(sha256 "$tmp")
if [ "$got" != "$SHA256" ]; then
	echo "sha256 mismatch for scrcpy-server v${VERSION}: got $got, want $SHA256" >&2
	exit 1
fi
mv "$tmp" "$out"
echo "ok: $out"
