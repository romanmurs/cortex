package dev.cortex.semantic;

import ai.djl.huggingface.tokenizers.jni.TokenizersLibrary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Uses only the bundled CPU JNI binding. DJL's general-purpose factory can query cloud metadata or
 * fetch native libraries even when given a local model.
 */
final class LocalTokenizer implements AutoCloseable {
    private static final TokenizersLibrary LIB = TokenizersLibrary.LIB;
    private static boolean loaded;
    private final long handle;

    LocalTokenizer(String json, int maxTokens) throws IOException {
        loadBundledLibrary();
        handle = LIB.createTokenizerFromString(json);
        try {
            LIB.setTruncation(handle, maxTokens, "LONGEST_FIRST", 0);
            LIB.setPaddingWithTokenAndId(handle, maxTokens, "LONGEST", "<pad>", 1, 1);
        } catch (RuntimeException | LinkageError e) {
            close();
            throw e;
        }
    }

    record Batch(long[][] tokenIds, long[][] mask, long[][] typeIds) {}

    Batch encode(String[] texts) {
        long[] encoded = LIB.batchEncode(handle, texts, true);
        try {
            int n = texts.length;
            var batch = new Batch(new long[n][], new long[n][], new long[n][]);
            for (int i = 0; i < n; i++) {
                batch.tokenIds[i] = LIB.getTokenIds(encoded[i]);
                batch.mask[i] = LIB.getAttentionMask(encoded[i]);
                batch.typeIds[i] = LIB.getTypeIds(encoded[i]);
            }
            return batch;
        } finally {
            for (long encoding : encoded) LIB.deleteEncoding(encoding);
        }
    }

    @Override
    public void close() {
        LIB.deleteTokenizer(handle);
    }

    private static synchronized void loadBundledLibrary() throws IOException {
        if (loaded) return;
        String osName = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String os =
                osName.startsWith("mac") ? "osx" : osName.startsWith("windows") ? "win" : "linux";
        String arch =
                switch (System.getProperty("os.arch")) {
                    case "aarch64", "arm64" -> "aarch64";
                    case "x86_64", "amd64" -> "x86_64";
                    default -> throw new IOException("Unsupported CPU for the local tokenizer");
                };
        String folder = "/native/lib/" + os + "-" + arch + "/cpu/";
        var libraries =
                os.equals("win")
                        ? List.of(
                                "libwinpthread-1.dll",
                                "libgcc_s_seh-1.dll",
                                "libstdc++-6.dll",
                                "tokenizers.dll")
                        : List.of(System.mapLibraryName("tokenizers"));
        Path temp = Files.createTempDirectory("cortex-tokenizers-").toAbsolutePath();
        temp.toFile().deleteOnExit();
        for (String file : libraries) {
            try (var source = TokenizersLibrary.class.getResourceAsStream(folder + file)) {
                if (source == null)
                    throw new IOException("Missing CPU tokenizer for " + os + "-" + arch);
                Path nativeFile = temp.resolve(file);
                nativeFile.toFile().deleteOnExit();
                Files.copy(source, nativeFile);
                System.load(nativeFile.toString());
            }
        }
        loaded = true;
    }
}
