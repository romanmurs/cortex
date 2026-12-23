#!/bin/sh
# Offline integration test. Gradle only sees a fresh temporary fixture.
set -eu
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/cortex-manifest.XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
root="$tmp/fixture with spaces"
out="$tmp/output/classpath.json"
mkdir -p "$root"
cd "$root"

cat > settings.gradle <<'GRADLE'
rootProject.name = 'manifest-fixture'
include 'orders', 'lib', 'lib:core', 'testsupport'
GRADLE

for project in orders lib lib/core testsupport; do
    mkdir -p "$project/src/main/java" "$project/src/test/java"
done
mkdir -p vendor/empty orders/additional orders/build/generated/java orders/src/other/java
jar --create --file vendor/a.jar -C vendor/empty .
jar --create --file vendor/b.jar -C vendor/empty .
jar --create --file vendor/test.jar -C vendor/empty .

cat > build.gradle <<'GRADLE'
subprojects {
    apply plugin: 'java-library'
    java.sourceCompatibility = path.startsWith(':lib') ? JavaVersion.VERSION_17 : JavaVersion.VERSION_21
}
project(':lib') {
    dependencies { api project(':lib:core') }
}
project(':orders') {
    tasks.named('compileJava') { options.release = 17 }
    sourceSets {
        main.java.srcDirs 'additional', 'build/generated/java'
        other
    }
    dependencies {
        implementation project(':lib')
        implementation files('../vendor/b.jar', '../vendor/a.jar', '../vendor/empty')
        testImplementation project(':testsupport')
        testImplementation files('../vendor/test.jar')
    }
}
gradle.taskGraph.whenReady { graph ->
    assert graph.allTasks*.path == [':cortexManifest'] : 'Unexpected build or test task'
}
GRADLE

"${GRADLE:-gradle}" --offline --console=plain --no-configuration-cache \
    --init-script "$script_dir/cortex.init.gradle" cortexManifest "-PcortexOutput=$out"

python3 - "$out" <<'PYTHON'
import json
from pathlib import Path
import sys

rows = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
keys = {"module", "sourceSet", "sourceRoots", "javaVersion", "classpath", "projectDependencies", "jdkHome"}
assert len(rows) == 8, rows
entries = {}
for entry in rows:
    assert set(entry) == keys, entry
    assert Path(entry["jdkHome"]).is_absolute() and Path(entry["jdkHome"]).is_dir(), entry
    assert all(Path(path).is_absolute() and Path(path).suffix == ".jar" and Path(path).is_file()
               for path in entry["classpath"]), entry
    entries[entry["module"], entry["sourceSet"]] = entry
for module in (":lib", ":lib:core", ":orders", ":testsupport"):
    for source_set in ("main", "test"):
        row = entries[module, source_set]
        path = module[1:].replace(":", "/")
        roots = {f"{path}/src/{source_set}/java"}
        if (module, source_set) == (":orders", "main"):
            roots.add("orders/additional")
        assert set(row["sourceRoots"]) == roots, row
        is_17 = module.startswith(":lib") or (module, source_set) == (":orders", "main")
        assert row["javaVersion"] == (17 if is_17 else 21), row

main = entries[":orders", "main"]
test = entries[":orders", "test"]
assert set(main["projectDependencies"]) == {":lib", ":lib:core"}, main
assert set(test["projectDependencies"]) == {":lib", ":lib:core", ":testsupport"}, test
assert [Path(path).name for path in main["classpath"]] == ["b.jar", "a.jar"], main
assert {Path(path).name for path in test["classpath"]} == {"b.jar", "a.jar", "test.jar"}, test
print("Verified 8 main/test entries, source roots, releases, JAR order and transitive project dependencies.")
PYTHON

# Preserve the last usable manifest if a source root would be ambiguous to the indexer.
cp "$out" "$out.previous"
cat >> build.gradle <<'GRADLE'
project(':orders') {
    sourceSets.test.java.srcDir 'additional'
}
GRADLE
if "${GRADLE:-gradle}" --offline --console=plain --no-configuration-cache \
    --init-script "$script_dir/cortex.init.gradle" cortexManifest "-PcortexOutput=$out" \
    > "$tmp/invalid.log" 2>&1; then
    echo "Expected overlapping main/test roots to be rejected" >&2
    exit 1
fi
grep -q 'Duplicate source root' "$tmp/invalid.log" || { cat "$tmp/invalid.log" >&2; exit 1; }
cmp "$out.previous" "$out"
echo "Verified that rejected exports leave the previous manifest untouched."
