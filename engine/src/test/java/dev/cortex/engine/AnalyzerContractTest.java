package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class AnalyzerContractTest {
    @Test
    void traversalAcceptsGraphFromAnotherLanguageWithoutJvmTypes() {
        SourceAnalyzer stub =
                inputs -> {
                    String path = inputs.getFirst().path();
                    var main = new Node("main", "FUNCTION", "main", ":", path, 1, Map.of());
                    var get = new Node("fetch", "FUNCTION", "fetch", ":", path, 5, Map.of());
                    var call = new Edge("main", "fetch", "CALLS", "RESOLVED", path, 2, "");
                    return new Graph(List.of(main, get), List.of(call), List.of());
                };
        var source = new Source(":", "main", "main.go", "package main", List.of(), 0);
        var graph = new GraphQuery(stub.analyze(List.of(source)));
        assertEquals("main.go", graph.walk("fetch", true, 1, null).nodes().get("main").path());
    }
}
