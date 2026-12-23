package dev.cortex.sqlite;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.cortex.model.Diagnostic;
import dev.cortex.model.Edge;
import dev.cortex.model.Graph;
import dev.cortex.model.Node;
import dev.cortex.model.Snapshot;
import dev.cortex.model.Store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One active snapshot per database. Replacing all rows in a single transaction also publishes the
 * search index and vectors. WAL readers retain their view.
 */
public final class SqliteStore implements Store {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> ATTRS = new TypeReference<>() {};
    private static final int APPLICATION_ID = 0x43525458; // CRTX
    private static final int SCHEMA = 1;
    private final Path file;

    private final boolean reuse;
    private volatile Snapshot cached;

    public SqliteStore(Path file) {
        this(file, false);
    }

    /** Retain one immutable snapshot in a long-lived reader. Publication always changes its ID. */
    public SqliteStore(Path file, boolean reuse) {
        this.reuse = reuse;
        this.file = file.toAbsolutePath().normalize();
    }

    @Override
    public void publish(Snapshot snapshot) {
        transaction(
                true,
                db -> {
                    int version = version(db);
                    if (version == 0) createSchema(db);
                    else clearSnapshot(db);

                    try (var insert =
                            db.prepareStatement("INSERT INTO snapshot VALUES (?, ?, ?, ?)")) {
                        insert.setString(1, snapshot.id());
                        insert.setString(2, snapshot.indexedAt());
                        insert.setString(3, snapshot.fingerprint());
                        insert.setString(4, snapshot.model());
                        insert.executeUpdate();
                    }
                    batch(
                            db,
                            "INSERT INTO inputs VALUES (?, ?)",
                            snapshot.inputs().entrySet(),
                            entry -> new Object[] {entry.getKey(), entry.getValue()});
                    var graph = snapshot.graph();
                    batch(
                            db,
                            "INSERT INTO nodes VALUES (?, ?, ?, ?, ?, ?, ?)",
                            graph.nodes(),
                            n ->
                                    new Object[] {
                                        n.id(),
                                        n.kind(),
                                        n.name(),
                                        n.module(),
                                        n.path(),
                                        n.line(),
                                        JSON.writeValueAsString(n.attrs())
                                    });
                    batch(
                            db,
                            "INSERT INTO symbols VALUES (?, ?, ?, ?)",
                            graph.nodes(),
                            SymbolSearch::document);
                    batch(
                            db,
                            "INSERT INTO edges VALUES (?, ?, ?, ?, ?, ?, ?)",
                            graph.edges(),
                            e ->
                                    new Object[] {
                                        e.from(),
                                        e.to(),
                                        e.kind(),
                                        e.status(),
                                        e.path(),
                                        e.line(),
                                        e.detail()
                                    });
                    batch(
                            db,
                            "INSERT INTO diagnostics VALUES (?, ?, ?, ?)",
                            graph.diagnostics(),
                            d -> new Object[] {d.code(), d.path(), d.line(), d.message()});
                    batch(
                            db,
                            "INSERT INTO vectors VALUES (?, ?)",
                            snapshot.vectors().entrySet(),
                            entry -> new Object[] {entry.getKey(), encode(entry.getValue())});
                    return null;
                });
    }

    @Override
    public Optional<Snapshot> read() {
        if (Files.notExists(file)) return Optional.empty();
        return transaction(
                false,
                db -> {
                    if (version(db) == 0) return Optional.empty();
                    try (var statement = db.createStatement();
                            var meta =
                                    statement.executeQuery(
                                            "SELECT id, indexed_at, fingerprint, model FROM"
                                                    + " snapshot")) {
                        if (!meta.next()) return Optional.empty();
                        var previous = cached;
                        if (reuse && previous != null && previous.id().equals(meta.getString(1)))
                            return Optional.of(previous);
                        var inputs = new LinkedHashMap<String, String>();
                        var nodes = new ArrayList<Node>();
                        var edges = new ArrayList<Edge>();
                        var diagnostics = new ArrayList<Diagnostic>();
                        var vectors = new LinkedHashMap<String, float[]>();
                        readRows(
                                db,
                                "SELECT path, fingerprint FROM inputs ORDER BY rowid",
                                r -> inputs.put(r.getString(1), r.getString(2)));
                        readRows(
                                db,
                                "SELECT id, kind, name, module, path, line, attrs FROM nodes ORDER"
                                        + " BY rowid",
                                r ->
                                        nodes.add(
                                                new Node(
                                                        r.getString(1),
                                                        r.getString(2),
                                                        r.getString(3),
                                                        r.getString(4),
                                                        r.getString(5),
                                                        r.getInt(6),
                                                        JSON.readValue(r.getString(7), ATTRS))));
                        readRows(
                                db,
                                "SELECT source, target, kind, status, path, line, detail FROM edges"
                                        + " ORDER BY rowid",
                                r ->
                                        edges.add(
                                                new Edge(
                                                        r.getString(1),
                                                        r.getString(2),
                                                        r.getString(3),
                                                        r.getString(4),
                                                        r.getString(5),
                                                        r.getInt(6),
                                                        r.getString(7))));
                        readRows(
                                db,
                                "SELECT code, path, line, message FROM diagnostics ORDER BY rowid",
                                r ->
                                        diagnostics.add(
                                                new Diagnostic(
                                                        r.getString(1),
                                                        r.getString(2),
                                                        r.getInt(3),
                                                        r.getString(4))));
                        readRows(
                                db,
                                "SELECT id, vector FROM vectors ORDER BY rowid",
                                r -> vectors.put(r.getString(1), decode(r.getBytes(2))));
                        var snapshot =
                                new Snapshot(
                                        meta.getString(1),
                                        meta.getString(2),
                                        meta.getString(3),
                                        meta.getString(4),
                                        inputs,
                                        new Graph(nodes, edges, diagnostics),
                                        vectors);
                        if (reuse) cached = snapshot;
                        return Optional.of(snapshot);
                    }
                });
    }

    @Override
    public List<String> search(String snapshotId, String query, int limit) {
        if (Files.notExists(file)) throw new IllegalStateException("SNAPSHOT_CHANGED");
        return transaction(
                false,
                db -> {
                    if (version(db) == 0) throw new IllegalStateException("SNAPSHOT_CHANGED");
                    try (var statement = db.createStatement();
                            var meta = statement.executeQuery("SELECT id FROM snapshot")) {
                        if (!meta.next() || !snapshotId.equals(meta.getString(1))) {
                            throw new IllegalStateException("SNAPSHOT_CHANGED");
                        }
                    }
                    // The token check and FTS query must see the same commit, even for an empty
                    // query.
                    return SymbolSearch.search(db, query, limit);
                });
    }

    private static int version(Connection db) throws SQLException {
        try (var statement = db.createStatement();
                var result =
                        statement.executeQuery(
                                """
                                SELECT user_version, application_id, EXISTS(SELECT 1 FROM sqlite_schema)
                                FROM pragma_user_version(), pragma_application_id()
                                """)) {
            if (!result.next()) throw new SQLException("Cannot identify database");
            int version = result.getInt(1);
            int application = result.getInt(2);
            if (version == 0 && application == 0 && !result.getBoolean(3)) return 0;
            if (application != APPLICATION_ID)
                throw new IllegalStateException("Not a Cortex database");
            if (version != SCHEMA)
                throw new IllegalStateException("Unsupported index schema " + version);
            return version;
        }
    }

    private static void createSchema(Connection db) throws SQLException {
        try (var s = db.createStatement()) {
            s.execute(
                    "CREATE TABLE snapshot (id TEXT PRIMARY KEY, indexed_at TEXT, fingerprint TEXT,"
                            + " model TEXT)");
            s.execute("CREATE TABLE inputs (path TEXT PRIMARY KEY, fingerprint TEXT)");
            s.execute(
                    "CREATE TABLE nodes (id TEXT PRIMARY KEY, kind TEXT, name TEXT, module TEXT,"
                            + " path TEXT, line INTEGER, attrs TEXT)");
            s.execute(
                    "CREATE VIRTUAL TABLE symbols USING fts5(id UNINDEXED, name, path, qualified)");
            s.execute(
                    "CREATE TABLE edges (source TEXT, target TEXT, kind TEXT, status TEXT, path"
                            + " TEXT, line INTEGER, detail TEXT)");
            s.execute("CREATE INDEX outgoing ON edges(source, kind)");
            s.execute("CREATE INDEX incoming ON edges(target, kind)");
            s.execute(
                    "CREATE TABLE diagnostics (code TEXT, path TEXT, line INTEGER, message TEXT)");
            s.execute("CREATE TABLE vectors (id TEXT PRIMARY KEY, vector BLOB)");
            s.execute("PRAGMA application_id=" + APPLICATION_ID);
            s.execute("PRAGMA user_version=" + SCHEMA);
        }
    }

    private static void clearSnapshot(Connection db) throws SQLException {
        try (var s = db.createStatement()) {
            s.executeUpdate("DELETE FROM symbols");
            s.executeUpdate("DELETE FROM vectors");
            s.executeUpdate("DELETE FROM edges");
            s.executeUpdate("DELETE FROM nodes");
            s.executeUpdate("DELETE FROM diagnostics");
            s.executeUpdate("DELETE FROM inputs");
            s.executeUpdate("DELETE FROM snapshot");
        }
    }

    private <T> T transaction(boolean write, Transaction<T> work) {
        try {
            if (write) Files.createDirectories(file.getParent());
            String url = "jdbc:sqlite:" + file.toUri().toASCIIString() + (write ? "" : "?mode=ro");
            try (var db = DriverManager.getConnection(url)) {
                if (write) {
                    // Even setting WAL changes the file header. Verify ownership first.
                    version(db);
                    try (var s = db.createStatement();
                            var mode = s.executeQuery("PRAGMA journal_mode=WAL")) {
                        if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
                            throw new SQLException("WAL unavailable");
                        }
                    }
                }
                db.setAutoCommit(false);
                try {
                    T result = work.run(db);
                    db.commit();
                    return result;
                } catch (SQLException | IOException | RuntimeException failure) {
                    try {
                        db.rollback();
                    } catch (SQLException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                    throw failure;
                }
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException(
                    write ? "Cannot publish Cortex index" : "Cannot read Cortex index", e);
        }
    }

    private static <T> void batch(
            Connection db, String sql, Iterable<T> items, RowEncoder<T> encoder)
            throws SQLException, IOException {
        try (PreparedStatement insert = db.prepareStatement(sql)) {
            int pending = 0;
            for (T item : items) {
                Object[] values = encoder.values(item);
                for (int i = 0; i < values.length; i++) insert.setObject(i + 1, values[i]);
                insert.addBatch();
                if (++pending == 256) {
                    insert.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) insert.executeBatch();
        }
    }

    private static void readRows(Connection db, String sql, RowReader reader)
            throws SQLException, IOException {
        try (var statement = db.createStatement();
                var rows = statement.executeQuery(sql)) {
            while (rows.next()) reader.read(rows);
        }
    }

    private static byte[] encode(float[] vector) {
        var bytes = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asFloatBuffer().put(vector);
        return bytes.array();
    }

    private static float[] decode(byte[] bytes) throws SQLException {
        if (bytes.length % Float.BYTES != 0) throw new SQLException("Invalid vector length");
        float[] vector = new float[bytes.length / Float.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector);
        return vector;
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T run(Connection db) throws SQLException, IOException;
    }

    @FunctionalInterface
    private interface RowEncoder<T> {
        Object[] values(T item) throws IOException;
    }

    @FunctionalInterface
    private interface RowReader {
        void read(ResultSet row) throws SQLException, IOException;
    }
}
