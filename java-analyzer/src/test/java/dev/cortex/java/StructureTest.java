package dev.cortex.java;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class StructureTest {
    @Test
    void findImplicitRecordAccessorAndKeepNameOnlyAssociationSeparateFromEvidence() {
        var g =
                new JavaAnalyzer()
                        .analyze(
                                List.of(
                                        new Source(
                                                ":app",
                                                "main",
                                                "src/main/java/example/Order.java",
                                                """
                                                package example;
                                                record Order(int id) {}
                                                class Sales { int get(Order order){return order.id();} }
                                                """,
                                                List.of(),
                                                21),
                                        new Source(
                                                ":app",
                                                "test",
                                                "src/test/java/example/OrderTest.java",
                                                """
                                                package example;
                                                import org.junit.jupiter.params.ParameterizedTest;
                                                class OrderTest {
                                                    @ParameterizedTest void sample(int count){}
                                                }
                                                """,
                                                List.of(),
                                                21)));
        assertTrue(
                g.nodes().stream()
                        .anyMatch(n -> n.kind().equals("PACKAGE") && n.name().equals("example")));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.status().equals("RESOLVED")
                                                && e.to().equals(":app:main:example.Order#id()")));
        assertFalse(g.edges().stream().anyMatch(e -> e.kind().equals("TEST_REFERENCES")));
        assertTrue(
                g.nodes().stream()
                        .anyMatch(
                                n ->
                                        n.kind().equals("TEST")
                                                && ":app:main:example.Order"
                                                        .equals(n.attrs().get("nameMatchOnly"))));
    }

    @Test
    void multipleVisibleDependenciesWithTheSameTypeCannotSilentlyBindToTheFirst() {
        var g =
                new JavaAnalyzer()
                        .analyze(
                                List.of(
                                        new Source(
                                                ":dep1",
                                                "main",
                                                "dep1/src/main/java/api/Order.java",
                                                "package api; public class Order {public int"
                                                    + " id(){return 1;}}",
                                                List.of(),
                                                21),
                                        new Source(
                                                ":dep2",
                                                "main",
                                                "dep2/src/main/java/api/Order.java",
                                                "package api; public class Order {public int"
                                                    + " id(){return 2;}}",
                                                List.of(),
                                                21),
                                        new Source(
                                                ":app",
                                                "main",
                                                "app/src/main/java/View.java",
                                                "class View { int get(api.Order o){return o.id();}"
                                                    + " }",
                                                List.of(),
                                                21,
                                                List.of(":dep1", ":dep2"))));
        assertTrue(
                g.diagnostics().stream().anyMatch(d -> d.code().equals("DUPLICATE_VISIBLE_TYPE")));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e -> e.kind().equals("CALLS") && e.status().equals("UNRESOLVED")));
    }
}
