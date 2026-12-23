#!/bin/sh
# The only network step. The JVM and Gradle do not run this installer.
set -eu

if [ "$#" -gt 1 ]; then
    echo "Expected at most one destination directory" >&2
    exit 2
fi
if [ "${1-}" = "--help" ]; then
    echo "Usage: sh semantic/install-model.sh [destination-directory]"
    exit 0
fi
target=${1:-"$HOME/.cache/cortex/models/e5-small"}
checksums=$(cd "$(dirname "$0")" && pwd)/src/main/resources/e5-small.sha256
revision=614241f622f53c4eeff9890bdc4f31cfecc418b3
url="https://huggingface.co/intfloat/multilingual-e5-small/resolve/$revision"

verify_model() (
    cd "$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum -c "$checksums"
    else
        shasum -a 256 -c "$checksums"
    fi
)

mkdir -p "$target"
if [ -e "$target/model.onnx" ] || [ -e "$target/tokenizer.json" ]; then
    if ! verify_model "$target"; then
        echo "Model files already exist but do not match. Choose an empty directory." >&2
        exit 1
    fi
else
    stage=$(mktemp -d "$target/.cortex-model.XXXXXXXX")
    trap 'rm -f "$stage/model.onnx" "$stage/tokenizer.json"; rmdir "$stage"' EXIT
    trap 'exit 1' HUP INT TERM
    curl -fsSL --proto '=https' --retry 3 "$url/onnx/model_qint8_avx512_vnni.onnx" -o "$stage/model.onnx"
    curl -fsSL --proto '=https' --retry 3 "$url/tokenizer.json" -o "$stage/tokenizer.json"
    verify_model "$stage"
    mv "$stage/model.onnx" "$stage/tokenizer.json" "$target/"
fi
printf 'Model directory: %s\n' "$(cd "$target" && pwd)"
