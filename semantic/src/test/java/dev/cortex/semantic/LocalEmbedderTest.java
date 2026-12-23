package dev.cortex.semantic;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.Embedder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

class LocalEmbedderTest {
    @Test
    void maskedPoolingIgnoresPaddingBeforeNormalization() {
        float[][] tokens = {{3, 0}, {0, 4}, {900, 0}};
        assertArrayEquals(
                new float[] {0.6f, 0.8f}, LocalEmbedder.pool(tokens, new long[] {1, 1, 0}), 1e-6f);
    }

    @Test
    void invalidVectorsCannotEnterAnIndex() {
        assertThrows(
                IllegalStateException.class,
                () -> LocalEmbedder.pool(new float[][] {{0, 0}}, new long[] {1}));
        assertThrows(
                IllegalStateException.class,
                () -> LocalEmbedder.pool(new float[][] {{Float.NaN}}, new long[] {1}));
    }

    @Test
    void missingModelDoesNotCreateOrDownloadAnything(@TempDir Path temp) {
        var path = temp.resolve("missing");
        assertThrows(IllegalArgumentException.class, () -> new LocalEmbedder(path));
        assertFalse(Files.exists(path));
    }

    @Test
    void rejectsCorruptArtifactsBeforeNativeCodeRuns(@TempDir Path temp) throws IOException {
        Files.writeString(temp.resolve("model.onnx"), "partial download");
        Files.writeString(temp.resolve("tokenizer.json"), "{}");
        var error = assertThrows(IllegalArgumentException.class, () -> new LocalEmbedder(temp));
        assertTrue(error.getMessage().contains("checksum"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CORTEX_TEST_MODEL", matches = ".+")
    void russianQuestionsRetrieveEnglishPassagesAcrossBatches() {
        var directory = Path.of(System.getenv("CORTEX_TEST_MODEL"));
        Embedder model = new LocalEmbedder(directory);
        try (model) {
            assertTrue(model.id().contains("multilingual-e5-small"));
            assertTrue(model.embed(List.of(), true).isEmpty());
            List<String> passages = new ArrayList<>();
            passages.add("method cancel Order");
            passages.add("method resize Image");
            passages.add("method reset Password");
            passages.addAll(java.util.Collections.nCopies(14, "method display Product Price"));
            passages.add("method resize Image");

            var docs = model.embed(passages, false);
            assertEquals(passages.size(), docs.size());
            var queries =
                    model.embed(
                            List.of(
                                    "Как отменить заказ?",
                                    "Как уменьшить размер картинки?",
                                    "Как сбросить забытый пароль?"),
                            true);
            assertEquals(3, queries.size());
            docs.forEach(LocalEmbedderTest::assertUnitVector);
            queries.forEach(LocalEmbedderTest::assertUnitVector);
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    if (i == j) continue;
                    assertTrue(
                            dot(queries.get(i), docs.get(i)) > dot(queries.get(i), docs.get(j)),
                            "expected " + passages.get(i) + " to outrank " + passages.get(j));
                }
            }
            // Dynamic quantization can induce small differences across batches.
            assertTrue(dot(docs.get(1), docs.getLast()) > 0.97);
            var longText = "очень длинный текст ".repeat(600);
            assertUnitVector(model.embed(List.of(longText), false).getFirst());
        }
        assertDoesNotThrow(model::close);
        assertThrows(IllegalStateException.class, () -> model.embed(List.of("cancel"), true));
    }

    private static void assertUnitVector(float[] v) {
        assertEquals(384, v.length);
        assertEquals(1.0, dot(v, v), 1e-5);
    }

    private static double dot(float[] a, float[] b) {
        double result = 0.0;
        for (int i = 0; i < a.length; i++) result += a[i] * b[i];
        return result;
    }
}
