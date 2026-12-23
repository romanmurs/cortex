#!/bin/sh
# Use only the bundled Orders project. Leave the user's Cortex index untouched.
set -eu
cd "$(dirname "$0")/.."
runtime=$(mktemp -d "${TMPDIR:-/tmp}/cortex-demo.XXXXXXXX")
trap 'rm -rf -- "$runtime"' EXIT
runtime=$(cd "$runtime" && pwd -P)
manifest="$runtime/orders.json"
export CORTEX_HOME="$runtime/index"
cli=launcher/build/install/cortex/bin/cortex

./gradlew --quiet :launcher:installDist
./gradlew --quiet -p samples/orders --no-configuration-cache \
    --init-script "$PWD/tools/cortex.init.gradle" cortexManifest "-PcortexOutput=$manifest"

"$cli" index --root samples/orders --manifest "$manifest" --lexical
"$cli" resolve 'repeated cancellation' --root samples/orders --manifest "$manifest" \
    --route 'POST /orders/{id}/cancel' --focus test --lexical --max-tokens 1000
