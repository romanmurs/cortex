package dev.cortex.java;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;

import dev.cortex.model.*;
import dev.cortex.model.Diagnostic;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.tools.*;

/** Analyses a frozen source snapshot. No build scripts, annotation processors or generated code. */
public final class JavaAnalyzer implements SourceAnalyzer {
    private final Supplier<JavaContributor> extension;

    public JavaAnalyzer() {
        this(() -> context -> {});
    }

    public JavaAnalyzer(Supplier<JavaContributor> extension) {
        this.extension = extension;
    }

    private record Scope(String module, String sourceSet) {}

    private static final class Input extends SimpleJavaFileObject {
        final Source source;

        Input(Source source) {
            super(uri(source.path()), Kind.SOURCE);
            this.source = source;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreErrors) {
            return source.content();
        }

        private static URI uri(String path) {
            try {
                return new URI("mem", null, "/" + path, null);
            } catch (java.net.URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }
    }

    @Override
    public Graph analyze(List<Source> sources) {
        var compiler =
                Objects.requireNonNull(
                        ToolProvider.getSystemJavaCompiler(), "Cortex requires a JDK");
        var groups =
                sources.stream()
                        .sorted(Comparator.comparing(Source::path))
                        .collect(
                                Collectors.groupingBy(
                                        s -> new Scope(s.module(), s.sourceSet()),
                                        LinkedHashMap::new,
                                        Collectors.toList()));
        Map<String, Node> nodes = new TreeMap<>();
        List<Edge> edges = new ArrayList<>();
        List<Diagnostic> problems = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            var own = entry.getValue();
            var sample = own.getFirst();
            List<Source> visible = new ArrayList<>(own);
            if (sample.sourceSet().equals("test"))
                visible.addAll(groups.getOrDefault(new Scope(sample.module(), "main"), List.of()));
            for (String module : new LinkedHashSet<>(sample.projectDependencies())) {
                if (!module.equals(sample.module()))
                    visible.addAll(groups.getOrDefault(new Scope(module, "main"), List.of()));
            }
            try (var files =
                    compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
                // An absent classpath would normally leak the launcher's own classes into the
                // index.
                files.setLocationFromPaths(
                        StandardLocation.CLASS_PATH,
                        sample.classpath().stream().map(Path::of).toList());
                files.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
                files.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of());
                var diagnostics = new DiagnosticCollector<JavaFileObject>();
                List<Input> inputs = visible.stream().map(Input::new).toList();
                var task =
                        (JavacTask)
                                compiler.getTask(
                                        new StringWriter(),
                                        files,
                                        diagnostics,
                                        List.of(
                                                "-proc:none",
                                                "-implicit:none",
                                                "--release",
                                                Integer.toString(sample.release())),
                                        null,
                                        inputs);
                List<CompilationUnitTree> units = new ArrayList<>();
                task.parse().forEach(units::add);
                task.analyze();
                var filesByUri =
                        inputs.stream().collect(Collectors.toMap(Input::toUri, f -> f.source));
                Map<String, NavigableSet<Long>> errors = new HashMap<>();
                for (var d : diagnostics.getDiagnostics()) {
                    if (d.getKind() != javax.tools.Diagnostic.Kind.ERROR) continue;
                    Source s =
                            d.getSource() == null ? sample : filesByUri.get(d.getSource().toUri());
                    if (s == null
                            || !s.module().equals(sample.module())
                            || !s.sourceSet().equals(sample.sourceSet())) continue;
                    errors.computeIfAbsent(s.path(), k -> new TreeSet<>()).add(d.getPosition());
                    // Messages may contain source snippets, values or absolute paths. Publish codes
                    // only.
                    problems.add(
                            new Diagnostic(
                                    "JAVA_ERROR",
                                    s.path(),
                                    (int) Math.max(1, d.getLineNumber()),
                                    d.getCode()));
                }
                var scope =
                        new JavaContext(task, sample, filesByUri, nodes, edges, problems, errors);
                scope.index(units, extension.get());
            } catch (IOException e) {
                throw new UncheckedIOException("Java analysis failed in " + entry.getKey(), e);
            }
        }
        // A richer test or consumer classpath can bind a dependency's incomplete signature
        // differently. It must not publish that binding as a known declaration in another scope.
        edges.replaceAll(
                edge -> {
                    if (edge.to().isEmpty() || nodes.containsKey(edge.to())) return edge;
                    problems.add(
                            new Diagnostic(
                                    "UNBOUND_CROSS_SCOPE",
                                    edge.path(),
                                    edge.line(),
                                    "Signature differs in the declaration's source set"));
                    return new Edge(
                            edge.from(),
                            "",
                            edge.kind(),
                            "UNRESOLVED",
                            edge.path(),
                            edge.line(),
                            edge.detail());
                });
        return new Graph(List.copyOf(nodes.values()), List.copyOf(edges), List.copyOf(problems));
    }
}
