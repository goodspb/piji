#!/bin/sh
# Packs the native piji binary for a release, in the layout JReleaser and the Homebrew formula expect:
# piji-<version>-<platform>.zip holding piji-<version>-<platform>/{bin/piji,LICENSE}.
# Usage: scripts/package-native.sh <version> <platform> [path/to/piji]
#   platform: osx-aarch_64, linux-x86_64 or linux-aarch_64 (JReleaser's names)
set -eu

[ $# -ge 2 ] || { echo "Usage: $0 <version> <platform> [path/to/piji]" >&2; exit 1; }
version=$1
platform=$2
bin=${3:-piji-cli/build/native/nativeCompile/piji}
[ -x "$bin" ] || { echo "No executable at $bin; run ./gradlew :piji-cli:nativeCompile first" >&2; exit 1; }

name="piji-$version-$platform"
out=build/release
rm -rf "$out/$name" "$out/$name.zip"
mkdir -p "$out/$name/bin"
cp "$bin" "$out/$name/bin/piji"
cp LICENSE "$out/$name/"
(cd "$out" && zip -qr "$name.zip" "$name")
rm -rf "$out/$name"
echo "$out/$name.zip"
