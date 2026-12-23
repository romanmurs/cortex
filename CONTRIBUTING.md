# Contributing to Cortex

## Report an analysis or context issue

Start with the [orders sample](samples/orders) or a small example you can share publicly. Include the Cortex version (`cortex --version`), JDK, operating system, search mode and whether you supplied a Gradle manifest. For MCP, include the client name, tool and sanitized arguments.

For example, after building the CLI, run these commands from the repository root.

```sh
cli=launcher/build/install/cortex/bin/cortex
"$cli" index --root samples/orders --lexical
"$cli" context --root samples/orders --lexical --route 'POST /orders/{id}/cancel' --verify-inputs
```

The route should lead to `OrderController.cancel(UUID)`, which calls `OrderService.cancel(UUID)`. If a step is missing, identify the first incorrect link and the call site you expected. Mention whether the result was partial or truncated. Missing dependency types can affect analysis without a manifest.

Use synthetic names and data. A short description of the result is usually enough. Keep private code, logs, indexes, manifests, credentials and absolute paths out of issues and pull requests. `resolve_task` returns source by default. Set `includeSource=false` or use `resolve --no-source` to omit excerpts. Review any remaining names, routes and paths before sharing.

## Check a change

The [CI workflow](.github/workflows/ci.yml) runs on Linux with JDK 21 and 25. To repeat the checks locally, use a full JDK, Python 3.12+ and a POSIX shell. The first build downloads Gradle and dependencies. These checks need no model or agent account.

```sh
python3 -m unittest discover -s benchmarks/agent -p 'test_*.py'
python3 -m unittest discover -s benchmarks/resolve -p 'test_*.py'
python3 -m unittest discover -s benchmarks/v3 -p 'test_*.py'
./gradlew test :launcher:installDist
./gradlew -p samples/orders test
GRADLE="$PWD/gradlew" ./tools/test-manifest.sh
cli=launcher/build/install/cortex/bin/cortex
"$cli" index --root samples/orders --lexical
"$cli" context --root samples/orders --lexical --route 'POST /orders/{id}/cancel' --verify-inputs
"$cli" resolve "cancel order" --root samples/orders --lexical --route 'POST /orders/{id}/cancel' --max-tokens 800
./tools/demo.sh
```

For a bug fix, a focused regression test helps show the difference. In the pull request, describe the behavior change, the checks you ran and any cases still unsupported. If the change affects what Cortex can infer or return, update the relevant [architecture notes](docs/architecture.md) or CLI example.
