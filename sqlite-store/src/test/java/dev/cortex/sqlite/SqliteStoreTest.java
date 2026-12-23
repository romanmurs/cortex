package dev.cortex.sqlite;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.Diagnostic;
import dev.cortex.model.Edge;
import dev.cortex.model.Graph;
import dev.cortex.model.Node;
import dev.cortex.model.Snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

class SqliteStoreTest {
    @TempDir Path temp;

    @Test
    void readingBeforeFirstIndexDoesNotCreateAnEmptyDatabase() {
        var db = temp.resolve("nested/index.sqlite");
        assertTrue(new SqliteStore(db).read().isEmpty());
        assertFalse(Files.exists(db.getParent()));
    }

    @Test
    void cannotPublishOverASeparateUnversionedDatabase() throws Exception {
        var db = temp.resolve("expenses.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE expenses (amount INTEGER)");
            statement.execute("INSERT INTO expenses VALUES (123)");
        }
        var before = Files.readAllBytes(db);
        assertThrows(IllegalStateException.class, () -> new SqliteStore(db).publish(sample("s1")));
        assertArrayEquals(before, Files.readAllBytes(db));
    }

    @Test
    void keepsSearchAndGraphInSyncAcrossMultipleWriteBatches() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        var nodes =
                IntStream.range(0, 513).mapToObj(i -> node("n" + i, "DeliverParcel" + i)).toList();
        var input = graphOnly("batch", nodes);
        store.publish(input);
        assertSameData(input, store.read().orElseThrow());
        assertEquals(513, store.search("batch", "deliver", 600).size());
        assertEquals(List.of("n512"), store.search("batch", "deliverparcel512", 10));
    }

    @Test
    void findsPackageAndModuleButSkipsProvisionalCoordinates() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        var id = "main:org.shipping.Payment#submit()@src/Temporary.java:9812";
        var method = new Node(id, "METHOD", "submit", ":api", "src/Payment.java", 22, Map.of());
        store.publish(graphOnly("index", List.of(method)));
        assertEquals(List.of(id), store.search("index", "shipping", 10));
        assertEquals(List.of(id), store.search("index", "api", 10));
        assertEquals(List.of(), store.search("index", "temporary 9812", 10));
    }

    @Test
    void reopeningPreservesGraphOrderRepeatedCallSitesUnknownTargetsAndExactVectors() {
        var db = temp.resolve("мои проекты/#1/index.sqlite");
        Snapshot input = sample("s1");
        new SqliteStore(db).publish(input);
        assertSameData(input, new SqliteStore(db).read().orElseThrow());
    }

    @Test
    void failedPublicationLeavesOldGraphVectorsAndSearchableNamesIntact() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        var old = sample("s1");
        store.publish(old);
        var node = node("conflict", "DeliveryStatus");
        var invalid = graphOnly("invalid", List.of(node, node));

        assertThrows(IllegalStateException.class, () -> store.publish(invalid));
        assertSameData(old, store.read().orElseThrow());
        assertEquals(List.of("s1-A"), store.search("s1", "refund", 1));
        assertEquals(List.of(), store.search("s1", "delivery", 1));
    }

    @Test
    void reindexRemovesDeletedDataAndRejectsSearchAgainstAnOlderSnapshot() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        store.publish(sample("s1"));
        var next = graphOnly("s2", List.of(node("n", "ShipItem")));
        store.publish(next);

        assertSameData(next, store.read().orElseThrow());
        assertEquals(List.of(), store.search("s2", "refund", 1));
        assertEquals(List.of("n"), store.search("s2", "ship", 1));
        var error = assertThrows(IllegalStateException.class, () -> store.search("s1", "", 0));
        assertEquals("SNAPSHOT_CHANGED", error.getMessage());
    }

    @Test
    void searchSplitsIdentifiersAndAcronymsRanksOrMatchesAndBreaksTiesById() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        store.publish(
                graphOnly(
                        "index",
                        List.of(
                                node("z", "HTTPClient"),
                                node("m", "RefundHTTPClient"),
                                node("a", "HTTPClient"))));

        assertEquals(List.of("m"), store.search("index", "refund client", 1));
        assertEquals(List.of("a", "z", "m"), store.search("index", "client", 5));
        assertEquals(List.of("m"), store.search("index", "refundhttpclient", 5));
        assertEquals(List.of("a", "z"), store.search("index", "http", 2));
        assertEquals(List.of(), store.search("index", "client", 0));
    }

    @Test
    void searchTreatsFtsAndSqlOperatorsAsTextAndSupportsUnicodePathsAndRoutes() {
        var store = new SqliteStore(temp.resolve("index.sqlite"));
        store.publish(sample("s1"));
        assertEquals(List.of(), store.search("s1", "* - () : \" !", 5));
        assertEquals(List.of("s1-A"), store.search("s1", "refund*\" OR NOT - : ('", 5));
        assertEquals(List.of("s1-B"), store.search("s1", "ОТМЕНА", 5));
        assertEquals(List.of("s1-B"), store.search("s1", "POST /invoices/{id}/void", 1));
        assertSameData(sample("s1"), store.read().orElseThrow());
    }

    @Test
    void readersNeverCombineAnOldIdWithANewGraphOrSearchIndex() throws Exception {
        var db = temp.resolve("index.sqlite");
        var writer = new SqliteStore(db);
        var reader = new SqliteStore(db);
        writer.publish(sample("0"));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var writes =
                    pool.submit(
                            () -> {
                                start.await();
                                for (int i = 1; i <= 20; i++)
                                    writer.publish(sample(String.valueOf(i)));
                                return null;
                            });
            start.countDown();
            for (int i = 0; i < 30; i++) {
                Snapshot actual = reader.read().orElseThrow();
                assertSameData(sample(actual.id()), actual);
                try {
                    assertEquals(
                            List.of(actual.id() + "-A"), reader.search(actual.id(), "refund", 1));
                } catch (IllegalStateException changed) {
                    assertEquals("SNAPSHOT_CHANGED", changed.getMessage());
                }
            }
            writes.get(15, TimeUnit.SECONDS);
            assertSameData(sample("20"), reader.read().orElseThrow());
        }
    }

    private static Node node(String id, String name) {
        return new Node(id, "METHOD", name, ":api", "api/Example.java", 10, Map.of());
    }

    private static Snapshot graphOnly(String id, List<Node> nodes) {
        return new Snapshot(
                id, "time", "fp", "", Map.of(), new Graph(nodes, List.of(), List.of()), Map.of());
    }

    private static Snapshot sample(String id) {
        var a = node(id + "-A", "issueRefund");
        var b =
                new Node(
                        id + "-B",
                        "ROUTE",
                        "POST /invoices/{id}/void",
                        ":app",
                        "src/Отмена.java",
                        3,
                        Map.of("route", "POST /invoices/{id}/void", "текст", "\"пример\"\n→ 🚀"));
        var graph =
                new Graph(
                        List.of(b, a),
                        List.of(
                                new Edge(b.id(), a.id(), "CALLS", "resolved", b.path(), 8, "one"),
                                new Edge(b.id(), a.id(), "CALLS", "resolved", b.path(), 9, "two"),
                                new Edge(
                                        a.id(),
                                        "",
                                        "CALLS",
                                        "unresolved",
                                        a.path(),
                                        11,
                                        "external()")),
                        List.of(new Diagnostic("MISSING", b.path(), 25, "Недоступно " + id)));
        return new Snapshot(
                id,
                "2026-01-01T10:00:00Z",
                "fingerprint-" + id,
                "model",
                Map.of(a.path(), "abc", b.path(), id),
                graph,
                Map.of(
                        a.id(),
                        new float[] {-0.0f, 0.1f, 1.0f},
                        b.id(),
                        new float[] {2, -3, Float.MIN_VALUE}));
    }

    private static void assertSameData(Snapshot expected, Snapshot actual) {
        assertEquals(expected.id(), actual.id());
        assertEquals(expected.indexedAt(), actual.indexedAt());
        assertEquals(expected.fingerprint(), actual.fingerprint());
        assertEquals(expected.model(), actual.model());
        assertEquals(expected.inputs(), actual.inputs());
        assertEquals(expected.graph(), actual.graph());
        assertEquals(expected.vectors().keySet(), actual.vectors().keySet());
        expected.vectors()
                .forEach((id, vector) -> assertArrayEquals(vector, actual.vectors().get(id)));
    }

    @Test
    void reuseOnlyForSamePublishedSnapshot() {
        var path = temp.resolve("cache.db");
        var writer = new SqliteStore(path);
        var reader = new SqliteStore(path, true);
        writer.publish(sample("one"));
        var original = reader.read().orElseThrow();
        assertSame(original, reader.read().orElseThrow());
        writer.publish(sample("two"));
        assertEquals("two", reader.read().orElseThrow().id());
        assertEquals("one", original.id());
    }
}
