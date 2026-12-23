package dev.cortex.model;

import java.util.List;

public interface Embedder extends AutoCloseable {
    String id();

    List<float[]> embed(List<String> texts, boolean query);

    @Override
    default void close() {}
}
