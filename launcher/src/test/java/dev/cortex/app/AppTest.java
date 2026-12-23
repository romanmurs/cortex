package dev.cortex.app;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

class AppTest {
    @TempDir Path root;
    static final ObjectMapper json = new ObjectMapper();

    private Path javaFile() throws Exception {
        Path p = root.resolve("src/main/java/Flow.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "class Flow { void submit() { cancel(); } void cancel() {} }");
        return p;
    }

    private String run(String stdin, int expected, String... args) throws Exception {
        var out = new ByteArrayOutputStream();
        var list = new ArrayList<>(List.of(args));
        list.addAll(
                List.of(
                        "--root",
                        root.toString(),
                        "--home",
                        root.resolve("cache").toString(),
                        "--format",
                        "json",
                        "--lexical"));
        int code =
                Main.run(
                        list.toArray(String[]::new),
                        new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
                        new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(expected, code, out.toString(StandardCharsets.UTF_8));
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void cachesVerifiedInputsRejectsStaleAndReplaces() throws Exception {
        var file = javaFile();
        assertEquals("NO_INDEX", json.readTree(run("", 2, "status")).get("error").asText());
        var id = json.readTree(run("", 0, "index")).get("snapshotId").asText();
        assertEquals(id, json.readTree(run("", 0, "index")).get("snapshotId").asText());
        var hit = json.readTree(run("", 0, "search", "cancel")).path("matches").get(0).path("node");
        assertTrue(hit.get("name").asText().contains("cancel"));
        var impact =
                json.readTree(
                        run(
                                "",
                                0,
                                "impact",
                                "--symbol",
                                hit.path("id").asText(),
                                "--verify-inputs"));
        assertTrue(impact.path("nodes").toString().contains("submit"));
        assertEquals("verified", impact.path("freshness").asText());
        Files.writeString(file, "class Flow { void changed() {} }");
        assertEquals(
                "STALE_INDEX",
                json.readTree(run("", 2, "search", "cancel")).path("error").asText());
        assertNotEquals(id, json.readTree(run("", 0, "index")).get("snapshotId").asText());
        assertTrue(json.readTree(run("", 0, "search", "cancel")).path("matches").isEmpty());
    }

    @Test
    void mcpSurvivesInvalidRequestAndKeepsWorkspaceLocal() throws Exception {
        javaFile();
        run("", 0, "index");
        var lines =
                run(
                                """
                                {
                                {"jsonrpc":"2.0","method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"check","version":"1"}},"id":1}
                                {"jsonrpc":"2.0","method":"notifications/initialized"}
                                {"jsonrpc":"2.0","method":"tools/list","id":2}
                                {"jsonrpc":"2.0","method":"tools/call","params":{"name":"index_status","arguments":{"root":"/"}},"id":3}
                                {"jsonrpc":"2.0","method":"tools/call","params":{"name":"search_symbols","arguments":{"query":"cancel"}},"id":4}
                                """,
                                0,
                                "serve",
                                "--stdio")
                        .lines()
                        .toList();
        assertEquals(5, lines.size());
        assertTrue(json.readTree(lines.get(0)).has("error"));
        assertEquals(5, json.readTree(lines.get(2)).at("/result/tools").size());
        assertTrue(lines.get(3).contains("error") || lines.get(3).contains("isError"));
        assertEquals(
                json.readTree(run("", 0, "search", "cancel")),
                json.readTree(lines.get(4)).at("/result/structuredContent"));
    }

    @Test
    void addingAndRemovingImplementationsRequiresAConsistentSnapshot() throws Exception {
        Path initial = javaFile();
        Files.writeString(
                initial,
                """
                import org.springframework.stereotype.Service;
                interface Sender { void send(); }
                @Service class Local implements Sender { public void send(){} }
                @Service class Consumer {
                    final Sender sender;
                    Consumer(Sender s){ sender = s; }
                    void run(){ sender.send(); }
                }
                """);
        String original = json.readTree(run("", 0, "index")).path("snapshotId").asText();
        String[] query = {"context", "--query", "Consumer.run()"};
        assertEquals(1, json.readTree(run("", 0, query)).path("possible").size());
        Path second = initial.resolveSibling("Remote.java");
        Files.writeString(
                second,
                """
                import org.springframework.stereotype.Service;
                @Service class Remote implements Sender { public void send(){} }
                """);
        assertEquals("STALE_INDEX", json.readTree(run("", 2, query)).get("error").asText());
        run("", 0, "index");
        assertEquals(2, json.readTree(run("", 0, query)).path("possible").size());
        assertEquals(
                "SNAPSHOT_CHANGED",
                json.readTree(run("", 2, "status", "--snapshot-id", original))
                        .get("error")
                        .asText());
        Files.delete(second);
        assertEquals("stale", json.readTree(run("", 0, "status")).get("state").asText());
        run("", 0, "index");
        assertFalse(run("", 0, query).contains("Remote"));
    }

    @Test
    void invalidWeightsNeverReplaceAWorkingSnapshot() throws Exception {
        javaFile();
        var original = json.readTree(run("", 0, "index")).path("snapshotId").asText();
        var output = new ByteArrayOutputStream();
        var code =
                Main.run(
                        new String[] {
                            "index",
                            "--model",
                            root.resolve("absent").toString(),
                            "--root",
                            root.toString(),
                            "--home",
                            root.resolve("cache").toString()
                        },
                        InputStream.nullInputStream(),
                        new PrintStream(output));
        assertEquals(2, code);
        assertEquals(
                "MODEL_UNAVAILABLE", json.readTree(output.toByteArray()).get("error").asText());
        assertEquals(original, json.readTree(run("", 0, "status")).path("snapshotId").asText());
    }

    @Test
    void resolveSupportsBothFormsAndMcp() throws Exception {
        javaFile();
        run("", 0, "index");
        var direct = json.readTree(run("", 0, "resolve", "Flow.cancel"));
        assertEquals("void cancel() {}", direct.path("snippets").path(0).path("text").asText());
        var cli = json.readTree(run("", 0, "resolve", "cancel", "--verify-inputs"));
        assertEquals("verified", cli.path("freshness").asText());
        assertTrue(cli.path("snippets").isArray());
        var text = new ByteArrayOutputStream();
        assertEquals(
                0,
                Main.run(
                        new String[] {
                            "resolve",
                            "cancel",
                            "--root",
                            root.toString(),
                            "--home",
                            root.resolve("cache").toString(),
                            "--lexical",
                            "--verify-inputs"
                        },
                        InputStream.nullInputStream(),
                        new PrintStream(text, true, StandardCharsets.UTF_8)));
        assertEquals(cli, json.readTree(text.toByteArray()));
        assertTrue(text.toString(StandardCharsets.UTF_8).lines().count() > 1);
        assertEquals(
                cli, json.readTree(run("", 0, "resolve", "--task", "cancel", "--verify-inputs")));
        var lines =
                run(
                                """
                                {"jsonrpc":"2.0","method":"initialize","params":{},"id":1}
                                {"jsonrpc":"2.0","method":"tools/call","params":{"name":"resolve_task","arguments":{"task":"cancel","root":"/"}},"id":2}
                                {"jsonrpc":"2.0","method":"tools/call","params":{"name":"resolve_task","arguments":{"task":"cancel","verifyInputs":true}},"id":3}
                                """,
                                0,
                                "serve",
                                "--stdio")
                        .lines()
                        .toList();
        assertTrue(json.readTree(lines.get(1)).at("/result/isError").asBoolean());
        assertEquals(cli, json.readTree(lines.get(2)).at("/result/structuredContent"));
        var result =
                json.readTree(
                        run(
                                "",
                                0,
                                "resolve",
                                "cancel",
                                "--impact",
                                "--max-tokens",
                                "8192",
                                "--no-tests",
                                "--no-source"));
        assertTrue(result.path("tests").isEmpty());
        assertTrue(result.path("snippets").isEmpty());
        assertEquals(
                "SNAPSHOT_CHANGED",
                json.readTree(run("", 2, "resolve", "cancel", "--snapshot-id", "old"))
                        .path("error")
                        .asText());
        Files.writeString(root.resolve("src/main/java/Flow.java"), "class Flow {}");
        assertEquals(
                "STALE_INDEX",
                json.readTree(run("", 2, "resolve", "cancel")).path("error").asText());
    }

    @Test
    void resolveValidatesArgumentsBeforeLookup() throws Exception {
        for (String[] argv :
                List.of(
                        new String[] {"resolve"},
                        new String[] {"resolve", " "},
                        new String[] {"resolve", "x", "--task", "y"},
                        new String[] {"resolve", "x", "--route", "GET /", "--symbol", "y"},
                        new String[] {"resolve", "x", "--max-tokens", "255"},
                        new String[] {"resolve", "x", "--max-tokens", "8193"},
                        new String[] {"search", "x", "--impact"})) {
            assertEquals(
                    "INVALID_ARGUMENT", json.readTree(run("", 2, argv)).path("error").asText());
        }
        assertDoesNotThrow(
                () -> Tools.validate("resolve_task", Map.of("task", "x", "maxTokens", 256)));
        assertThrows(
                dev.cortex.engine.Problem.class,
                () -> Tools.validate("resolve_task", Map.of("task", "x", "includeTests", "false")));
    }

    @Test
    void focusValidationAndUnknownTransports() throws Exception {
        javaFile();
        run("", 0, "index");
        assertEquals(
                "multi",
                json.readTree(run("", 0, "resolve", "Flow.cancel", "--focus", "multi"))
                        .path("focus")
                        .asText());
        assertEquals(
                "INVALID_ARGUMENT",
                json.readTree(run("", 2, "resolve", "Flow.cancel", "--focus", "bad"))
                        .path("error")
                        .asText());
        assertEquals(
                "INVALID_ARGUMENT",
                json.readTree(run("", 2, "search", "cancel", "--focus", "edit"))
                        .path("error")
                        .asText());
        run("", 2, "index", "--socket", "a");
        run("", 2, "daemon");
    }

    @Test
    void secondIndexerCannotPublishOverTheFirst() throws Exception {
        javaFile();
        String id = json.readTree(run("", 0, "index")).path("snapshotId").asText();
        Path gate =
                root.resolve("cache").resolve(new Workspace(root, null).storeName() + ".writer");
        try (var channel =
                        java.nio.channels.FileChannel.open(
                                gate, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = channel.lock()) {
            assertEquals(
                    "INDEX_BUSY",
                    json.readTree(run("", 2, "index", "--force")).path("error").asText());
            assertEquals(id, json.readTree(run("", 0, "status")).path("snapshotId").asText());
        }
        assertNotEquals(
                id, json.readTree(run("", 0, "index", "--force")).path("snapshotId").asText());
    }
}
