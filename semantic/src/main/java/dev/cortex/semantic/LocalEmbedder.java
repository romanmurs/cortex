package dev.cortex.semantic;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import dev.cortex.model.Embedder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** CPU-only inference with the pinned multilingual E5 model. */
public final class LocalEmbedder implements Embedder {
    private static final int MAX_TOKENS = 256;
    private static final int BATCH_SIZE = 16;
    private final OrtEnvironment environment;
    private final OrtSession session;
    private final LocalTokenizer tokenizer;
    private boolean closed;

    public LocalEmbedder(Path directory) {
        try {
            var checksums = new Properties();
            try (var in = LocalEmbedder.class.getResourceAsStream("/e5-small.sha256")) {
                if (in == null) throw new IllegalStateException("Missing E5 checksums");
                checksums.load(in);
            }
            byte[] model = verified(directory.resolve("model.onnx"), checksums, 118346824);
            byte[] vocabulary = verified(directory.resolve("tokenizer.json"), checksums, 17082730);

            environment = OrtEnvironment.getEnvironment();
            environment.setTelemetry(false);
            tokenizer =
                    new LocalTokenizer(new String(vocabulary, StandardCharsets.UTF_8), MAX_TOKENS);
            try (var options = new OrtSession.SessionOptions()) {
                options.setInterOpNumThreads(1);
                options.setIntraOpNumThreads(
                        Math.min(Runtime.getRuntime().availableProcessors(), 4));
                session = environment.createSession(model, options);
            } catch (OrtException | RuntimeException | LinkageError e) {
                tokenizer.close();
                throw e;
            }
        } catch (IOException | OrtException | LinkageError e) {
            throw new IllegalStateException("Could not initialize local multilingual E5", e);
        }
    }

    private static byte[] verified(Path file, Properties hashes, int size) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("Missing local model file " + file.getFileName());
        }
        if (Files.size(file) == size) {
            byte[] bytes = Files.readAllBytes(file);
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
                if (file.getFileName()
                        .toString()
                        .equals(hashes.getProperty(HexFormat.of().formatHex(digest)))) {
                    return bytes;
                }
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
        throw new IllegalArgumentException(
                "Local model checksum mismatch for " + file.getFileName());
    }

    @Override
    public String id() {
        return "intfloat/multilingual-e5-small@614241f6:qint8:mean-l2:" + MAX_TOKENS;
    }

    @Override
    public synchronized List<float[]> embed(List<String> texts, boolean query) {
        if (closed) throw new IllegalStateException("Embedder closed");
        var vectors = new ArrayList<float[]>(texts.size());
        String prefix = query ? "query: " : "passage: ";
        for (int offset = 0; offset < texts.size(); offset += BATCH_SIZE) {
            int end = Math.min(offset + BATCH_SIZE, texts.size());
            var lines =
                    texts.subList(offset, end).stream().map(prefix::concat).toArray(String[]::new);
            var batch = tokenizer.encode(lines);
            try (var ids = OnnxTensor.createTensor(environment, batch.tokenIds());
                    var mask = OnnxTensor.createTensor(environment, batch.mask());
                    var types = OnnxTensor.createTensor(environment, batch.typeIds());
                    var output =
                            session.run(
                                    Map.of(
                                            "input_ids",
                                            ids,
                                            "attention_mask",
                                            mask,
                                            "token_type_ids",
                                            types))) {
                var hidden = (float[][][]) output.get(0).getValue();
                for (int i = 0; i < lines.length; i++)
                    vectors.add(pool(hidden[i], batch.mask()[i]));
            } catch (OrtException e) {
                throw new IllegalStateException("Local multilingual E5 inference failed", e);
            }
        }
        return vectors;
    }

    static float[] pool(float[][] tokens, long[] mask) {
        float[] vector = new float[tokens[0].length];
        for (int i = 0; i < tokens.length; i++) {
            if (mask[i] == 0) continue;
            for (int j = 0; j < vector.length; j++) vector[j] += tokens[i][j];
        }
        // L2 normalization cancels the common divisor of the masked mean.
        double normSquared = 0;
        for (float value : vector) normSquared += (double) value * value;
        if (normSquared == 0 || !Double.isFinite(normSquared)) {
            throw new IllegalStateException("Invalid local embedding");
        }
        double norm = Math.sqrt(normSquared);
        for (int i = 0; i < vector.length; i++) vector[i] /= norm;
        return vector;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            session.close();
        } catch (OrtException e) {
            throw new IllegalStateException("Failed to close local E5 session", e);
        } finally {
            tokenizer.close();
        }
    }
}
