package dev.cortex.app;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.cortex.engine.*;
import dev.cortex.model.*;
import dev.cortex.semantic.LocalEmbedder;
import dev.cortex.spring.SpringAnalyzer;
import dev.cortex.sqlite.SqliteStore;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.*;

public final class Main {
    public static final String VERSION = "0.3.0-alpha.2";
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String HELP =
            """
            Cortex 0.3  |  Local Java and Spring code intelligence

            cortex index [--force]                  Publish one consistent workspace snapshot
            cortex status [--verify-inputs]         Inspect the index and diagnostic counts
            cortex resolve TASK                    Find relevant code, tests and links in one call
            cortex search QUERY [--limit N]         Rank symbols by exact, lexical and local vector evidence
            cortex context --route 'POST /path'    Trace an endpoint to calls and reference tests
            cortex context --symbol ID             Trace a symbol from search
            cortex context --query QUERY           Trace the highest-ranked result
            cortex impact --symbol ID              Find callers, routes and tests
            cortex serve --stdio                   Run the five read-only MCP tools

            cortex daemon --socket FILE           Keep this workspace and model in memory (Unix)
            cortex connect --socket FILE          Connect an MCP stdio client to the daemon

            Common options
              --root DIR        Source workspace (defaults to current directory)
              --home DIR        Index directory, also CORTEX_HOME (default ~/.cache/cortex)
              --model DIR       Local multilingual E5 files, also CORTEX_MODEL
              --lexical         Disable the model, including environment defaults
              --manifest FILE   Explicit local Gradle classpath export for this workspace
              --format json     Compact JSON (default is a human-readable report)
              --verify-inputs   Check content fingerprints in addition to file metadata
              --snapshot-id ID  Reject changes since a previous call
            Resolve accepts TASK or --task TASK, optionally --route or --symbol,
            --impact, --no-source, --no-tests, --focus auto|test|edit|flow|multi
            and --max-tokens 256..8192 (default 1500).
            Search accepts --kind and --module. Traversal accepts --depth 0..6,
            --max-bytes 1024..65536 and --include-candidates or --no-candidates.
            """;
    private static final Map<String, String> COMMANDS =
            Map.of(
                    "status",
                    "index_status",
                    "search",
                    "search_symbols",
                    "context",
                    "get_task_context",
                    "impact",
                    "get_impact",
                    "resolve",
                    "resolve_task");
    private static final Map<String, String> KEYS =
            Map.ofEntries(
                    Map.entry("--query", "query"),
                    Map.entry("--symbol", "symbolId"),
                    Map.entry("--route", "route"),
                    Map.entry("--task", "task"),
                    Map.entry("--focus", "focus"),
                    Map.entry("--kind", "kind"),
                    Map.entry("--module", "module"),
                    Map.entry("--snapshot-id", "snapshotId"),
                    Map.entry("--limit", "limit"),
                    Map.entry("--max-bytes", "maxBytes"),
                    Map.entry("--max-tokens", "maxTokens"),
                    Map.entry("--depth", "depth"));

    public static void main(String[] args) {
        System.exit(run(args, System.in, System.out));
    }

    static int run(String[] args, InputStream in, PrintStream out) {
        if (args.length == 0 || List.of(args).contains("--help") || args[0].equals("help")) {
            out.print(HELP);
            return 0;
        }
        if (args[0].equals("--version")) {
            out.println(VERSION);
            return 0;
        }
        String command = args[0];
        boolean daemon = "daemon".equals(command);
        boolean serve = "serve".equals(command);
        boolean connect = "connect".equals(command);
        try {
            if (connect) {
                if (args.length != 3 || !args[1].equals("--socket"))
                    throw Tools.invalid("Use connect --socket FILE");
                Daemon.connect(Path.of(args[2]), in, out);
                return 0;
            }
            if (!daemon && !serve && !COMMANDS.containsKey(command) && !command.equals("index"))
                throw Tools.invalid("Unknown command. Run cortex --help.");
            var options = new HashMap<String, String>();
            var params = new HashMap<String, Object>();
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--impact" -> params.put("impact", true);
                    case "--no-source" -> params.put("includeSource", false);
                    case "--no-tests" -> params.put("includeTests", false);
                    case "--verify-inputs" -> params.put("verifyInputs", true);
                    case "--include-candidates", "--no-candidates" ->
                            params.put("includeCandidates", arg.equals("--include-candidates"));
                    case "--force", "--stdio", "--lexical" -> options.put(arg, "true");
                    case "--root", "--home", "--manifest", "--model", "--format", "--socket" ->
                            options.put(arg, value(args, ++i));
                    default -> {
                        if (KEYS.containsKey(arg)) {
                            String key = KEYS.get(arg), raw = value(args, ++i);
                            if (command.equals("resolve") && params.containsKey(key))
                                throw Tools.invalid("Duplicate argument " + arg);
                            if (Set.of("depth", "limit", "maxBytes", "maxTokens").contains(key))
                                params.put(key, Integer.valueOf(raw));
                            else params.put(key, raw);
                        } else if (!arg.startsWith("-")
                                && command.equals("search")
                                && !params.containsKey("query")) params.put("query", arg);
                        else if (!arg.startsWith("-")
                                && command.equals("resolve")
                                && !params.containsKey("task")) params.put("task", arg);
                        else throw Tools.invalid("Unknown option. Run cortex --help.");
                    }
                }
            }
            if (daemon != options.containsKey("--socket"))
                throw Tools.invalid("daemon requires --socket FILE in a private directory.");
            if ((daemon || serve || command.equals("index")) && !params.isEmpty())
                throw Tools.invalid("Unexpected query parameters.");
            String format = options.getOrDefault("--format", "text");
            if (!Set.of("text", "json").contains(format))
                throw Tools.invalid("Expected --format text or json.");
            if (options.containsKey("--force") && !command.equals("index")
                    || options.containsKey("--stdio") && !serve)
                throw Tools.invalid("Invalid command option.");
            var root = Path.of(options.getOrDefault("--root", "."));
            var workspace =
                    new Workspace(
                            root,
                            options.containsKey("--manifest")
                                    ? Path.of(options.get("--manifest"))
                                    : null);
            var defaultHome =
                    Path.of(System.getProperty("user.home"), ".cache", "cortex").toString();
            var home =
                    Path.of(
                            options.getOrDefault(
                                    "--home",
                                    System.getenv().getOrDefault("CORTEX_HOME", defaultHome)));
            String modelDir = options.getOrDefault("--model", System.getenv("CORTEX_MODEL"));
            Embedder model = null;
            String warning = null;
            boolean graphOnly =
                    command.equals("impact")
                            || (command.equals("context") && !params.containsKey("query"));
            if (!graphOnly && modelDir != null && !options.containsKey("--lexical")) {
                try {
                    model = new LocalEmbedder(Path.of(modelDir));
                } catch (RuntimeException | LinkageError e) {
                    warning =
                            "Cannot load the selected local E5 model. Check weights and platform.";
                }
            }
            try (Embedder active = model;
                    var store = new SqliteStore(home.resolve(workspace.storeName()), daemon)) {
                Cortex cortex = new Cortex(workspace, store, new SpringAnalyzer(), active, warning);
                if (daemon) {
                    if (warning != null) throw new Problem("MODEL_UNAVAILABLE", warning);
                    store.read()
                            .orElseThrow(() -> new Problem("NO_INDEX", "Run cortex index first."));
                    Daemon.listen(Path.of(options.get("--socket")), cortex);
                    return 0;
                }
                if (serve) {
                    new Mcp(cortex).serve(in, out);
                    return 0;
                }
                var answer =
                        command.equals("index")
                                ? publish(cortex, home, workspace, options.containsKey("--force"))
                                : cortex.request(COMMANDS.get(command), params);
                if (format.equals("json")) out.println(JSON.writeValueAsString(answer));
                else Report.print(out, answer);
                return 0;
            }
        } catch (Exception | LinkageError e) {
            var problem =
                    e instanceof Problem p
                            ? p
                            : new Problem(
                                    e instanceof IllegalArgumentException
                                            ? "INVALID_ARGUMENT"
                                            : "FAILED",
                                    Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
            if (connect || serve || daemon)
                System.err.println(problem.code() + " " + problem.getMessage());
            else
                try {
                    out.println(JSON.writeValueAsString(problem.body()));
                } catch (IOException fallback) {
                    out.println(problem.code());
                }
            return 2;
        }
    }

    private static Map<String, Object> publish(
            Cortex cortex, Path home, Workspace workspace, boolean force) throws IOException {
        Files.createDirectories(home);
        Path gate = home.resolve(workspace.storeName() + ".writer");
        // Keep the lock file in place so overlapping processes always lock the same inode.
        try (var file =
                        FileChannel.open(
                                gate,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                LinkOption.NOFOLLOW_LINKS);
                var lock = file.tryLock()) {
            if (lock != null) return cortex.index(force);
        } catch (OverlappingFileLockException ignored) {
            /* Same JVM already owns the writer. */
        }
        throw new Problem("INDEX_BUSY", "Another index writer is active for this workspace.");
    }

    private static String value(String[] args, int i) {
        if (i >= args.length) throw Tools.invalid("Option requires a value.");
        return args[i];
    }
}
