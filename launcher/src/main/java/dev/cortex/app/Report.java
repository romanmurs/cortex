package dev.cortex.app;

import dev.cortex.engine.Retrieval;
import dev.cortex.model.*;

import java.io.IOException;
import java.io.PrintStream;
import java.util.*;
import java.util.stream.Collectors;

final class Report {
    @SuppressWarnings("unchecked")
    static void print(PrintStream out, Map<String, Object> data) throws IOException {
        if (data.containsKey("snippets")) {
            out.println(Main.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            return;
        }
        out.printf(
                "CORTEX   %s   ·   %s   ·   %s%n",
                data.get("snapshotId"), data.get("completeness"), data.get("freshness"));
        if (data.containsKey("state")) {
            out.printf(
                    "%s   %s sources   %s symbols   %s edges   %s vectors   %s%n",
                    data.get("state"),
                    data.get("sourceCount"),
                    data.get("nodeCount"),
                    data.get("edgeCount"),
                    data.get("vectors"),
                    data.get("searchMode"));
        }
        if (data.containsKey("matches")) {
            var matches = (List<Retrieval.Match>) data.get("matches");
            out.println(
                    "Search   " + data.get("searchMode") + "   ·   " + matches.size() + " results");
            for (var match : matches) {
                var n = match.node();
                out.printf(
                        "%n%-12s %s   [%s]%n  %s:%d%n  %s%n",
                        n.kind(),
                        n.name(),
                        String.join(" + ", match.signals()),
                        n.path(),
                        n.line(),
                        n.id());
            }
        }
        if (data.containsKey("nodes")) {
            if ("ranked".equals(data.get("selection"))) {
                out.println(
                        "Top search result "
                                + data.get("matchSignals")
                                + ". Verify the entry before making changes.");
            }
            var nodes = (List<Node>) data.get("nodes");
            var byId = nodes.stream().collect(Collectors.toMap(Node::id, Node::name));
            var possible = (Set<String>) data.get("possible");
            out.printf("%nEntry    %s%n", data.get("entry"));
            for (var n : nodes)
                out.printf(
                        "  %s %-10s %s   %s:%d%s%n",
                        possible.contains(n.id()) ? "?" : "·",
                        n.kind(),
                        n.name(),
                        n.path(),
                        n.line(),
                        n.attrs().containsKey("transactional") ? "   @Transactional" : "");
            out.println("\nEvidence");
            for (Edge e : (List<Edge>) data.get("relations"))
                out.printf(
                        "  %s  %s → %s   [%s] %s:%d%n",
                        byId.get(e.from()),
                        e.kind(),
                        byId.getOrDefault(e.to(), e.detail()),
                        e.status(),
                        e.path(),
                        e.line());
        }
        if (Boolean.TRUE.equals(data.get("truncated"))) out.println("  … output truncated");
        if (data.containsKey("warning")) out.println("  " + data.get("warning"));
        if (((Number) data.get("diagnosticCount")).intValue() > 0)
            out.println("\nDiagnostics   " + data.get("diagnosticCount") + " in snapshot");
        for (var d : (List<Diagnostic>) data.getOrDefault("diagnostics", List.of()))
            out.printf("  %s   %s:%d   %s%n", d.code(), d.path(), d.line(), d.message());
    }
}
