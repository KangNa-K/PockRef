#!/usr/bin/env bash
set -euo pipefail

native_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
binding_dir="$1"
library_dir="$2"
abi_list="${3:-arm64-v8a,armeabi-v7a,x86_64,x86}"
cd "$native_dir"

cargo_bin="${CARGO_HOME:-$HOME/.cargo}/bin/cargo"
if [[ ! -x "$cargo_bin" ]]; then
    cargo_bin="$(command -v cargo || true)"
fi
if [[ -z "$cargo_bin" ]]; then
    echo 'Install the Rust toolchain declared in rust-toolchain.toml.' >&2
    exit 1
fi
export PATH="$(dirname "$cargo_bin"):$PATH"
if ! cargo ndk --version >/dev/null 2>&1; then
    echo 'Install cargo-ndk using cargo install cargo-ndk --version 4.1.2 --locked.' >&2
    exit 1
fi

export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$native_dir/target}"
cargo build --locked --release -p pockref-android
case "$(uname -s)" in
    Darwin) host_library="$CARGO_TARGET_DIR/release/libpockref_android.dylib" ;;
    Linux) host_library="$CARGO_TARGET_DIR/release/libpockref_android.so" ;;
    *) echo 'Native binding generation requires a macOS or Linux host.' >&2; exit 1 ;;
esac
mkdir -p "$binding_dir" "$library_dir"
cargo run --locked --release \
    -p pockref-android --features bindgen --bin uniffi-bindgen -- generate \
    --library "$host_library" \
    --language kotlin \
    --config "$native_dir/pockref-android/uniffi.toml" \
    --out-dir "$binding_dir" \
    --no-format

ndk_targets=()
IFS=',' read -ra requested_abis <<< "$abi_list"
for abi in "${requested_abis[@]}"; do
    case "$abi" in
        arm64-v8a|armeabi-v7a|x86_64|x86) ndk_targets+=(-t "$abi") ;;
        *) echo "Unsupported Android ABI $abi" >&2; exit 1 ;;
    esac
done
# A changed ABI subset must not package stale libraries from a previous build.
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
    rm -f "$library_dir/$abi/libpockref_android.so"
done
# Use compatible ELF LOAD alignment for every packaged ABI, including 32-bit
# targets. Keep these flags target-specific so host binding builds are unchanged.
for rust_target in AARCH64_LINUX_ANDROID ARMV7_LINUX_ANDROIDEABI X86_64_LINUX_ANDROID I686_LINUX_ANDROID; do
    flags_variable="CARGO_TARGET_${rust_target}_RUSTFLAGS"
    existing_flags="${!flags_variable:-}"
    printf -v "$flags_variable" '%s' "${existing_flags:+$existing_flags }-C link-arg=-Wl,-z,max-page-size=16384"
    export "$flags_variable"
done
cargo ndk "${ndk_targets[@]}" --platform 24 --output-dir "$library_dir" \
    build --locked --release -p pockref-android --lib
