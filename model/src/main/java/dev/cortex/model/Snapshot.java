package dev.cortex.model;

import java.util.Map;

public record Snapshot(
        String id,
        String indexedAt,
        String fingerprint,
        String model,
        Map<String, String> inputs,
        Graph graph,
        Map<String, float[]> vectors) {}
