package dev.cortex.java;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.Graph;
import dev.cortex.model.Source;

import org.junit.jupiter.api.Test;

import java.util.List;

class SourceBoundsTest {
    private static Graph analyze(String sourceSet, String file, String text) {
        String path = "src/" + sourceSet + "/java/" + file + ".java";
        var source = new Source(":app", sourceSet, path, text, List.of(), 21);
        return new JavaAnalyzer().analyze(List.of(source));
    }

    private static void bounds(Graph graph, String name, String kind, int first, int last) {
        var node =
                graph.nodes().stream().filter(n -> name.equals(n.name())).findFirst().orElseThrow();
        assertEquals(kind, node.kind());
        assertEquals(first, node.line());
        assertEquals(Integer.toString(last), node.attrs().get("endLine"));
    }

    @Test
    void utf16RangeIncludesAnnotationsAndExcludesNeighborsSharingBoundaryLines() {
        String prefix = "class Cart {\r\n    String icon = \"🛒\"; ";
        String declaration = "@Deprecated\r\n    public String label() { return \"🛍\"; }";
        String code = prefix + declaration + " int size() { return 0; }\r\n}";
        var graph = analyze("main", "Cart", code);
        var node =
                graph.nodes().stream()
                        .filter(n -> n.name().equals("Cart.label()"))
                        .findFirst()
                        .orElseThrow();
        int start = Integer.parseInt(node.attrs().get("sourceStart"));
        int end = Integer.parseInt(node.attrs().get("sourceEnd"));
        assertEquals(declaration, code.substring(start, end));
        assertEquals("2", node.attrs().get("sourceStartLine"));
        assertEquals(3, node.line());
        assertEquals("3", node.attrs().get("endLine"));
    }

    @Test
    void declarationsUseInclusivePhysicalLinesEvenWithCrLfAndBracesInStrings() {
        var graph =
                analyze(
                        "main",
                        "Cart",
                        """
                        class Cart {
                            Cart() {
                                clear();
                            }
                            void clear() {}
                            String label() {
                                return "}";
                            } // Do not include the next declaration.
                            int size() { return 0; }
                        }
                        """
                                .replace("\n", "\r\n"));
        bounds(graph, "Cart.<init>()", "CONSTRUCTOR", 2, 4);
        bounds(graph, "Cart.clear()", "METHOD", 5, 5);
        bounds(graph, "Cart.label()", "METHOD", 6, 8);
        bounds(graph, "Cart.size()", "METHOD", 9, 9);
    }

    @Test
    void testMethodsEndAtTheirOwnClosingBrace() {
        var graph =
                analyze(
                        "test",
                        "CartTest",
                        """
                        import org.junit.jupiter.api.Test;
                        import org.junit.jupiter.params.ParameterizedTest;
                        class CartTest {
                            @Test
                            void clear() {
                                assert true;
                            }
                            @ParameterizedTest void sample(int size) {}
                        }
                        """);
        bounds(graph, "CartTest.clear()", "TEST", 5, 7);
        bounds(graph, "CartTest.sample(int)", "TEST", 8, 8);
    }

    @Test
    void syntheticAndExternalMethodsHaveNoSourceRange() {
        var graph =
                analyze(
                        "main",
                        "Cart",
                        """
                        record Cart(int size) {
                            int capacity() { return Math.abs(size()); }
                        }
                        """);
        var generated =
                graph.nodes().stream()
                        .filter(
                                n ->
                                        n.attrs().containsKey("recordAccessor")
                                                || n.attrs().containsKey("external"))
                        .toList();
        assertEquals(2, generated.size());
        for (String key : List.of("sourceStart", "sourceEnd", "sourceStartLine", "endLine"))
            assertTrue(generated.stream().noneMatch(n -> n.attrs().containsKey(key)));
    }
}
