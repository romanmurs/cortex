# Export a Gradle classpath

Use this optional [Gradle init script](https://docs.gradle.org/current/userguide/init_scripts.html) when Cortex needs to resolve Java references across subprojects or into third-party libraries. The standard source-only index works without it.

Run the export **only in a trusted build**. Gradle evaluates build scripts and plugins and may resolve dependencies or provision a Java toolchain. The export task declares no dependencies on compilation, testing or code generation. Cortex never runs Gradle during indexing.

## Usage

From the root of the Java build, set the path to the Cortex checkout and choose a local destination outside the repository. The exporter replaces the destination file on success.

```sh
CORTEX_DIR=/absolute/path/to/cortex
MANIFEST="$HOME/.cache/cortex/orders-classpath.json"
./gradlew --no-configuration-cache \
  --init-script "$CORTEX_DIR/tools/cortex.init.gradle" \
  cortexManifest "-PcortexOutput=$MANIFEST"
cortex index --root . --manifest "$MANIFEST"
```

Add `--offline` to the Gradle invocation when all required artifacts and toolchains are already available locally. Keep the manifest private. It contains machine-specific paths. Run the export and index again after changing dependencies, source roots or compiler settings.

## Scope

The JSON array has one entry for each Java project's `main` and `test` source sets.

| Field | Content |
|---|---|
| `module`, `sourceSet` | Gradle project path, e.g. `:shop:orders`, and source set name |
| `sourceRoots` | Java source directories relative to the build root, including additional roots declared on the source set |
| `javaVersion`, `jdkHome` | Numeric compiler release (falling back to source compatibility) and absolute compiler installation path |
| `classpath` | Absolute external and local JAR paths in Gradle's resolved order |
| `projectDependencies` | Paths of other projects visible on the resolved compile classpath, including transitive API dependencies |

Supported targets are Java 17 and 21 in a single build using the Java or Java Library plugin. The script uses the Gradle 8.2+ [build path API](https://docs.gradle.org/current/javadoc/org/gradle/api/artifacts/component/BuildIdentifier.html). The smoke test ran on Gradle 9.4.1 and JDK 21.

The script skips the project's build directory and conventional output or generated directories such as `build`, `out`, `target`, `generated`, `generated-sources` and `generated-test-sources`. Custom generators writing to ordinary source directories cannot be distinguished from handwritten code. External or duplicate source roots and dependencies on included builds fail export. Custom task-only classpaths, class directories, source-file filters and extra source sets are outside this format.

## Smoke test

Run `./tools/test-manifest.sh` from the Cortex checkout with Gradle, JDK 21 (including `jar`) and Python 3 on PATH. Set `GRADLE` to an absolute Gradle executable path to choose another installation. The script creates an offline fixture under the system temporary directory and checks dependency visibility, JAR order, release selection, source roots and preservation of the prior manifest on failure.
