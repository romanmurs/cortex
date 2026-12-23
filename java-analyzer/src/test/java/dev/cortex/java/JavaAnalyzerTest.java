package dev.cortex.java;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class JavaAnalyzerTest {
    private static Source source(String module, String code) {
        return new Source(module, "main", module + "/src/main/java/P.java", code, List.of(), 21);
    }

    @Test
    void identitiesIgnoreLineOffsetsButSeparateModulesAndOverloads() {
        var text =
                """
                package api;
                public class P {
                    record Nested(int n) {}
                    void take(java.util.List<String> a) {}
                    void take(Nested b) {}
                    Runnable task(){return () -> take(new Nested(2));}
                }
                """;
        Graph g = new JavaAnalyzer().analyze(List.of(source("a", text), source("b", text)));
        var methods = g.nodes().stream().filter(n -> n.name().contains(".take(")).toList();
        assertEquals(4, methods.size());
        assertTrue(methods.stream().anyMatch(n -> n.id().endsWith("#take(java.util.List)")));
        assertEquals(
                2,
                g.edges().stream()
                        .filter(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.to().contains("#take(")
                                                && e.to().contains("Nested")
                                                && e.status().equals("RESOLVED")
                                                && e.line() == 6)
                        .count());
        var changed = new JavaAnalyzer().analyze(List.of(source("a", "\n" + text)));
        assertTrue(
                changed.nodes().stream()
                        .allMatch(n -> g.nodes().stream().anyMatch(m -> m.id().equals(n.id()))));
    }

    @Test
    void incompleteTypesAndPartialSyntaxDoNotFabricateResolvedCalls() {
        var g =
                new JavaAnalyzer()
                        .analyze(
                                List.of(
                                        source(
                                                "a",
                                                """
                                                package api;
                                                public class P {
                                                    void save(String s) {}
                                                    void save(Integer i) {}
                                                    void run(Missing client) { save(client.payload()); }
                                                    void malformed( {
                                                }
                                                """)));
        assertFalse(g.diagnostics().isEmpty());
        assertFalse(g.nodes().isEmpty());
        assertTrue(
                g.edges().stream()
                        .noneMatch(e -> e.kind().equals("CALLS") && e.status().equals("RESOLVED")));
    }

    @Test
    void doesNotInferModuleVisibilityFromSharedNames() {
        var service = source("service", "package api; public class P {public void doWork(){}}");
        var caller = source("client", "package ui; public class P {void f(api.P s){s.doWork();}}");
        var g = new JavaAnalyzer().analyze(List.of(service, caller));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.to().isEmpty()
                                                && e.status().equals("UNRESOLVED")
                                                && e.detail().contains("doWork")));
    }
}
