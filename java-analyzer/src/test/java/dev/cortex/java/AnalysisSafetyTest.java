package dev.cortex.java;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class AnalysisSafetyTest {
    private static Graph index(String snippet) {
        return new JavaAnalyzer()
                .analyze(
                        List.of(
                                new Source(
                                        ":",
                                        "main",
                                        "src/main/java/Sample.java",
                                        snippet,
                                        List.of(),
                                        21)));
    }

    @Test
    void cannotSeeCortexClassesOnLauncherClasspath() {
        var g = index("class Sample { void f(dev.cortex.model.Node n){ n.line(); } }");
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e -> e.kind().equals("CALLS") && e.status().equals("UNRESOLVED")));
    }

    @Test
    void ambiguousNullDoesNotBindToFirstOverload() {
        var g =
                index(
                        """
                        class Sample {
                            void use(Integer i) {}
                            void use(String i) {}
                            void run(){use(null);}
                        }
                        """);
        assertTrue(
                g.edges().stream()
                        .noneMatch(e -> e.kind().equals("CALLS") && e.status().equals("RESOLVED")),
                g.toString());
    }

    @Test
    void syntheticCallsAreNotDeclarationsAndLambdaCallsKeepDistinctOffsets() {
        var g =
                index(
                        """
                        class Sample {
                            void run(){ Runnable r = () -> { save(); save(); }; }
                            void save(){}
                        }
                        """);
        assertEquals(
                2, g.edges().stream().distinct().filter(e -> e.kind().equals("CALLS")).count());
        assertTrue(g.nodes().stream().noneMatch(n -> n.kind().equals("CONSTRUCTOR")));
    }

    @Test
    void aMissingLombokGetterIsAnUnresolvedCall() {
        var g =
                index(
                        """
                        import lombok.Getter;
                        @Getter class Sample {
                            String value;
                            void print(){System.out.println(getValue());}
                        }
                        """);
        assertTrue(g.diagnostics().stream().anyMatch(d -> d.code().contains("LOMBOK")));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.status().equals("UNRESOLVED")
                                                && e.detail().contains("getValue")));
    }

    @Test
    void testAndMainWithIncompatibleBindingsHaveNoDanglingLinks() {
        var main =
                new Source(
                        ":app",
                        "main",
                        "src/main/java/Sample.java",
                        "class Sample { void use(External v) {} }",
                        List.of(),
                        21);
        var test =
                new Source(
                        ":app",
                        "test",
                        "src/test/java/SampleTest.java",
                        "class SampleTest {void f(Sample s){ s.use(new External()); }} class"
                            + " External {}",
                        List.of(),
                        21);
        var g = new JavaAnalyzer().analyze(List.of(main, test));
        for (var edge : g.edges())
            assertTrue(
                    edge.to().isEmpty()
                            || g.nodes().stream().anyMatch(n -> n.id().equals(edge.to())),
                    edge.toString());
    }
}
