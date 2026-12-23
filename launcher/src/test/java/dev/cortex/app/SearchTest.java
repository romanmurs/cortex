package dev.cortex.app;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.engine.Problem;
import dev.cortex.engine.Retrieval;
import dev.cortex.model.*;
import dev.cortex.sqlite.SqliteStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

class SearchTest {
    @TempDir Path temp;

    private Cortex app(List<Node> nodes, Embedder model) throws Exception {
        Path file = temp.resolve("src/main/java/Sample.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class Sample {}");
        var app =
                new Cortex(
                        new Workspace(temp, null),
                        new SqliteStore(temp.resolve("index.db")),
                        sources -> new Graph(nodes, List.of(), List.of()),
                        model,
                        null);
        app.index(false);
        return app;
    }

    private Node endpoint(String id) {
        return new Node(
                id, "ENDPOINT", "POST /cancel", ":" + id, "src/main/java/Sample.java", 1, Map.of());
    }

    @Test
    void moduleSearchRanksTheVisibleResultsFirst() throws Exception {
        var nodes = new ArrayList<Node>();
        for (int i = 0; i < 110; i++) nodes.add(endpoint(String.format("a%04d", i)));
        nodes.add(endpoint("z0000"));
        var result =
                app(nodes, null)
                        .request("search_symbols", Map.of("query", "cancel", "module", ":z0000"));
        var matches = (List<?>) result.get("matches");
        assertEquals(1, matches.size());
        var first = (Retrieval.Match) matches.getFirst();
        assertEquals("z0000", first.node().id());
        assertEquals(1.0 / 31, first.score(), 1e-8);
    }

    @Test
    void contextRejectsDuplicateExactNamesEvenViaQuery() throws Exception {
        var cortex = app(List.of(endpoint("a"), endpoint("b")), null);
        var e =
                assertThrows(
                        Problem.class,
                        () -> cortex.request("get_task_context", Map.of("query", "POST /cancel")));
        assertEquals("AMBIGUOUS_ENTRY", e.code());
        assertEquals(Map.of("candidates", List.of("a", "b")), e.body().get("details"));
    }

    @Test
    void queryFailurePreservesLexicalResultsWithinBudget() throws Exception {
        var cortex =
                app(
                        List.of(endpoint("a")),
                        new Embedder() {
                            public String id() {
                                return "broken-at-query";
                            }

                            public List<float[]> embed(List<String> texts, boolean query) {
                                if (query) throw new IllegalStateException("ONNX failed");
                                return List.of(new float[] {1, 0});
                            }
                        });
        var search = cortex.request("search_symbols", Map.of("query", "cancel"));
        assertEquals("lexical", search.get("searchMode"));
        assertTrue(search.containsKey("warning"));
        assertEquals(1, ((List<?>) search.get("matches")).size());
        var context =
                cortex.request("get_task_context", Map.of("query", "cancel", "maxBytes", 1024));
        assertEquals("a", context.get("entry"));
        assertEquals("ranked", context.get("selection"));
        assertEquals(List.of("fts"), context.get("matchSignals"));
        var exact = cortex.request("get_task_context", Map.of("query", "POST /cancel"));
        assertEquals("exact", exact.get("selection"));
        assertEquals("lexical", context.get("searchMode"));
        assertTrue(context.containsKey("warning"));
        assertTrue(Main.JSON.writeValueAsBytes(context).length <= 1024);
    }
}
