package dev.cortex.model;

import java.util.List;

public record Graph(List<Node> nodes, List<Edge> edges, List<Diagnostic> diagnostics) {}
