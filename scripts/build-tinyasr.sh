#!/usr/bin/env bash
# Builds the TinyASR library from its pinned commit. The files go into a folder outside this repository.
# Usage: scripts/build-tinyasr.sh <folder> [x86_64]
# Without x86_64 it builds app/src/main/jniLibs/arm64-v8a/libtinyasr.so. With x86_64 it builds the library for the
# emulator. Never commit or publish that one, see THIRD_PARTY.md. Use it with -Pemulator=<folder>/jniLibs.
# Needs Rust 1.101.0 with the Android target, and ANDROID_NDK_HOME (28.0.13004108).
set -euo pipefail
commit=c2e03f26442ab2e4b9e14c3919a85eede2f86d84
folder=${1:?Name a folder outside this repository.}
if [ "${2:-}" = x86_64 ]; then abi=x86_64 target=x86_64-linux-android; else abi=arm64-v8a target=aarch64-linux-android; fi

mkdir -p "$folder"
if [ ! -d "$folder/source" ]; then
  # The repository also holds all models. Get only the source.
  git clone --quiet --filter=blob:none --sparse --no-checkout https://github.com/dkaraush/tinyasr "$folder/source"
  git -C "$folder/source" sparse-checkout set src include
fi
git -C "$folder/source" checkout --quiet "$commit"

linker=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)/${target}29-clang
if [ -f "$linker.cmd" ]; then linker=$linker.cmd; fi
name=$(echo "$target" | tr 'a-z-' 'A-Z_')
export "CARGO_TARGET_${name}_LINKER=$linker"
(cd "$folder/source" && cargo rustc --release --lib --crate-type cdylib --features c-api --target "$target")

mkdir -p "$folder/jniLibs/$abi"
cp "$folder/source/target/$target/release/libtinyasr.so" "$folder/jniLibs/$abi/"
sha256sum "$folder/jniLibs/$abi/libtinyasr.so"
