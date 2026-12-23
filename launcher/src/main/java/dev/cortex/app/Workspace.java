package dev.cortex.app;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.cortex.model.Source;

import org.eclipse.jgit.ignore.FastIgnoreRule;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Captures the same paths for cheap metadata checks and full verification. Never follows source
 * links.
 */
final class Workspace {
    private static final Pattern PATH =
            Pattern.compile("^(?:(.*)/)?src/(main|test)/java/.+\\.java$");
    private static final Set<String> SKIP =
            Set.of(".git", ".gradle", ".idea", ".cortex", "target", "build", "out", "node_modules");
    private static final Set<String> BUILD =
            Set.of(
                    "settings.gradle",
                    "settings.gradle.kts",
                    "build.gradle",
                    "build.gradle.kts",
                    "pom.xml",
                    "libs.versions.toml",
                    "gradle.properties");
    private final Path root, manifest;

    record Capture(List<Source> sources, Map<String, String> inputs, String fingerprint) {}

    record Module(
            String module,
            String sourceSet,
            List<String> sourceRoots,
            int javaVersion,
            List<String> classpath,
            List<String> projectDependencies,
            String jdkHome) {}

    private record Rule(Path dir, FastIgnoreRule matcher) {}

    Workspace(Path root, Path manifest) throws IOException {
        this.root = root.toRealPath();
        if (!Files.isDirectory(this.root))
            throw new IllegalArgumentException("Expected a project directory");
        this.manifest = manifest;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String key(String value) {
        return HexFormat.of().formatHex(digest().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static void update(MessageDigest hash, String key) {
        hash.update(key.getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
    }

    private String relative(Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    String storeName() {
        return key(root.toString()).substring(0, 32) + ".sqlite";
    }

    private static boolean ignored(List<Rule> rules, Path p, boolean dir) {
        for (int i = rules.size() - 1; i >= 0; i--) {
            var rule = rules.get(i);
            String name = rule.dir().relativize(p).toString().replace('\\', '/');
            if (rule.matcher().isMatch(name, dir)) return rule.matcher().getResult();
        }
        return false;
    }

    private final class Scan {
        final TreeMap<String, String> inputs = new TreeMap<>();
        final TreeMap<Path, Module> modules = new TreeMap<>();
        final List<Source> sources = new ArrayList<>();
        final MessageDigest hash = digest();
        final boolean full;

        Scan(boolean full) {
            this.full = full;
        }

        void stamp(Path p, String id) throws IOException {
            var attr =
                    Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile())
                throw new IllegalArgumentException("Expected an ordinary file for " + id);
            inputs.put(id, attr.size() + "@" + attr.lastModifiedTime());
        }

        byte[] read(Path p, String id) throws IOException {
            stamp(p, id);
            if (Files.size(p) > 16 * 1024 * 1024)
                throw new IllegalArgumentException("Input exceeds 16 MiB: " + id);
            if (!full) return new byte[0];
            byte[] data = Files.readAllBytes(p);
            update(hash, id);
            hash.update(digest().digest(data));
            return data;
        }

        void configure() throws IOException {
            update(hash, "cortex:0.2-alpha:2:" + Runtime.version().feature());
            if (manifest == null) return;
            stamp(manifest, "@manifest");
            if (Files.size(manifest) > 16 * 1024 * 1024)
                throw new IllegalArgumentException("Manifest exceeds 16 MiB");
            byte[] data = Files.readAllBytes(manifest);
            hash.update(digest().digest(data));
            var specs = new ObjectMapper().readValue(data, Module[].class);
            var jars = new TreeSet<Path>();
            for (var spec : specs) {
                if (spec.module() == null
                        || spec.sourceRoots() == null
                        || !Set.of("main", "test").contains(Objects.toString(spec.sourceSet(), ""))
                        || (spec.javaVersion() != 17 && spec.javaVersion() != 21))
                    throw new IllegalArgumentException(
                            "Invalid manifest entry. Specify module, sourceRoots, main/test, Java"
                                    + " 17 or 21.");
                var cp = new ArrayList<String>();
                for (String path :
                        spec.classpath() == null ? List.<String>of() : spec.classpath()) {
                    Path jar = root.resolve(path).toRealPath();
                    if (!jar.toString().endsWith(".jar"))
                        throw new IllegalArgumentException(
                                "Only local classpath JARs are supported");
                    cp.add(jar.toString());
                    jars.add(jar);
                }
                var entry =
                        new Module(
                                spec.module(),
                                spec.sourceSet(),
                                spec.sourceRoots(),
                                spec.javaVersion(),
                                List.copyOf(cp),
                                Objects.requireNonNullElse(spec.projectDependencies(), List.of()),
                                spec.jdkHome());
                for (String path : spec.sourceRoots()) {
                    var src = root.resolve(path).normalize();
                    if (!src.startsWith(root)
                            || (Files.exists(src) && !src.toRealPath().startsWith(root)))
                        throw new IllegalArgumentException("External source root rejected");
                    if (modules.putIfAbsent(src, entry) != null)
                        throw new IllegalArgumentException(
                                "Duplicate source root " + relative(src));
                }
            }
            for (Path jar : jars) {
                String id = "@jar/" + key(jar.toString());
                stamp(jar, id);
                if (full) {
                    update(hash, id);
                    try (var stream = new DigestInputStream(Files.newInputStream(jar), digest())) {
                        stream.transferTo(OutputStream.nullOutputStream());
                        hash.update(stream.getMessageDigest().digest());
                    }
                }
            }
        }

        Module module(Path p) {
            if (manifest != null) {
                for (Path parent = p.getParent();
                        parent != null && parent.startsWith(root);
                        parent = parent.getParent()) {
                    Module entry = modules.get(parent);
                    if (entry != null) return entry;
                }
                return null;
            }
            var m = PATH.matcher(relative(p));
            if (!m.matches()) return null;
            return new Module(
                    ":" + Objects.toString(m.group(1), "").replace('/', ':'),
                    m.group(2),
                    List.of(),
                    21,
                    List.of(),
                    List.of(),
                    null);
        }

        void walk(Path dir, List<Rule> parent) throws IOException {
            List<Rule> rules = parent;
            var ignore = dir.resolve(".gitignore");
            if (Files.isRegularFile(ignore, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.size(ignore) > 1024 * 1024)
                    throw new IllegalArgumentException("Oversized .gitignore");
                stamp(ignore, relative(ignore));
                var lines = Files.readAllLines(ignore);
                update(hash, relative(ignore));
                rules = new ArrayList<>(parent);
                for (String line : lines) {
                    update(hash, line);
                    var rule = new FastIgnoreRule(line);
                    if (!rule.isEmpty()) rules.add(new Rule(dir, rule));
                }
            }
            List<Path> paths;
            try (var stream = Files.list(dir)) {
                paths = stream.sorted().toList();
            }
            for (var p : paths) {
                if (Files.isSymbolicLink(p)) continue;
                String name = p.getFileName().toString();
                boolean folder = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
                if ((folder && SKIP.contains(name)) || ignored(rules, p, folder)) continue;
                if (folder) {
                    walk(p, rules);
                    continue;
                }
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                if (BUILD.contains(name)) {
                    read(p, relative(p));
                    continue;
                }
                if (!name.endsWith(".java")) continue;
                Module m = module(p);
                if (m == null) continue;
                byte[] data = read(p, relative(p));
                if (full)
                    sources.add(
                            new Source(
                                    m.module(),
                                    m.sourceSet(),
                                    relative(p),
                                    new String(data, StandardCharsets.UTF_8),
                                    m.classpath(),
                                    m.javaVersion(),
                                    m.projectDependencies()));
            }
        }
    }

    Capture capture(boolean full) throws IOException {
        var scan = new Scan(full);
        scan.configure();
        scan.walk(root, List.of());
        return new Capture(
                List.copyOf(scan.sources),
                Map.copyOf(scan.inputs),
                full ? HexFormat.of().formatHex(scan.hash.digest()) : "");
    }
}
