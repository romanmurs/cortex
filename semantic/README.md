# Local multilingual search

Use a Russian question such as `Как отменить заказ?` to find an English identifier such as `cancelOrder`. Cortex embeds short symbol descriptions and queries on the CPU. The model helps rank candidates. Source locations and call relationships still come from static analysis.

## Install the optional model

From the repository root, run the installer with a POSIX shell, `curl` and either `sha256sum` or `shasum`. This is the only step that downloads model files. The first Gradle build also needs access to its dependencies.

```sh
sh semantic/install-model.sh
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"
```

To choose a different location, pass a destination directory to the script. Keep the weights outside the source tree. On a disconnected machine, copy the verified directory from a connected machine and use its absolute path.

The script fetches about 129 MiB from the [MIT-licensed multilingual E5 small model](https://huggingface.co/intfloat/multilingual-e5-small) at [revision 614241f6](https://huggingface.co/intfloat/multilingual-e5-small/tree/614241f622f53c4eeff9890bdc4f31cfecc418b3). It saves `onnx/model_qint8_avx512_vnni.onnx` as `model.onnx` alongside `tokenizer.json`. Both the installer and the JVM verify [SHA-256 checksums](src/main/resources/e5-small.sha256). Running the installer again reuses verified files. If a file is missing from a partial installation or has changed, choose a fresh directory.

## Build and query the same index

With `CORTEX_MODEL` set, supply your Java project's path and use the same model for both commands.

```sh
./gradlew :launcher:installDist
cortex=./launcher/build/install/cortex/bin/cortex
project=/absolute/path/to/your/java-project
"$cortex" index --root "$project" --format json
"$cortex" search "Как отменить заказ?" --root "$project" --format json
```

Check the index response for `"searchMode":"hybrid"` and a positive `vectors` count. You can also pass `--model /absolute/path/to/e5-small` on each command or set `CORTEX_MODEL` in the MCP server's environment. Reindex when switching a lexical index to hybrid mode. Use `--lexical` for text search alone.

## Verify the adapter

```sh
CORTEX_TEST_MODEL="$CORTEX_MODEL" ./gradlew :semantic:test
```

With a populated Gradle cache you can add `--offline`. The real-model test checks three Russian questions against English method names, batch boundaries, normalization, truncation and cleanup. Without `CORTEX_TEST_MODEL`, only the tests for artifact validation and vector pooling run.

## Runtime details

- The JVM uses ONNX Runtime and the CPU tokenizer JNI library bundled in the Maven artifacts. Native extraction requires a writable temporary directory that permits loading shared libraries. Inference uses local files, with ONNX telemetry disabled. The tokenizer loads directly from the JAR, bypassing DJL's cloud metadata lookup and native download logic.
- The adapter processes up to 16 inputs per batch. It adds the E5 `query: ` or `passage: ` prefix, truncates at 256 tokens including special tokens, masks padding during mean pooling and L2-normalizes each 384-dimensional vector. The index records the model revision and encoding strategy.
- The model is a general multilingual retriever. Exact symbol names remain useful for abbreviations and project-specific vocabulary. Interpret cosine similarities as relative rankings. Dynamic quantization can introduce small differences across batches and CPU platforms.

## Model credit

The optional weights come directly from [intfloat/multilingual-e5-small](https://huggingface.co/intfloat/multilingual-e5-small) under the MIT license. The repository and build exclude the weights. For the retrieval method and evaluation, see Liang Wang et al., [Multilingual E5 Text Embeddings Technical Report](https://arxiv.org/abs/2402.05672).
