package dev.cortex.model;

import java.util.Map;

public record Node(
        String id,
        String kind,
        String name,
        String module,
        String path,
        int line,
        Map<String, String> attrs) {}
