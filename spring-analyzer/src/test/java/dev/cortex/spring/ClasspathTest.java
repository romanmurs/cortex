package dev.cortex.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.*;

class ClasspathTest {
    private static final String MAIN =
            """
            package demo;
            import java.util.UUID;
            import org.springframework.data.jpa.repository.JpaRepository;
            import org.springframework.stereotype.Service;
            import org.springframework.context.annotation.Profile;
            import org.springframework.web.bind.annotation.PostMapping;
            import org.springframework.web.bind.annotation.RestController;
            import org.springframework.transaction.annotation.Transactional;
            record Order(UUID id) {}
            interface OrdersRepository extends JpaRepository<Order,UUID> {}
            interface Events { void fire(Order order); }
            @Service @Profile("one") class Kafka implements Events { public void fire(Order order) {} }
            @Service @Profile("two") class Outbox implements Events { public void fire(Order order) {} }
            @Service class Orders {
                private final OrdersRepository orders;
                private final Events events;
                Orders(OrdersRepository orders, Events events) {
                    this.orders = orders;
                    this.events = events;
                }
                @Transactional
                public void cancel(UUID id) {
                    Order order = orders.findById(id).orElseThrow();
                    events.fire(order);
                }
            }
            @RestController class Controller {
                private final Orders orders;
                Controller(Orders orders) { this.orders = orders; }
                @PostMapping("/orders/{id}/cancel")
                public void cancel(UUID id) { orders.cancel(id); }
            }
            """;
    private static final String TEST =
            """
            package demo;
            import org.junit.jupiter.api.Test;
            class OrdersTest {
                Orders orders;
                @Test void testCancel() { orders.cancel(java.util.UUID.randomUUID()); }
            }
            """;

    @Test
    void completeAndSourceOnlyIndexHaveSameFlowWithDifferentConfidence() throws Exception {
        var cp = List.of(System.getProperty("fixture.classpath").split(File.pathSeparator));
        var testCp = new ArrayList<>(cp);
        testCp.add(
                new File(Test.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                        .toString());
        var complete = inspect(cp, testCp);
        assertEquals(List.of(), complete.diagnostics());
        assertTrue(
                complete.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.status().equals("RESOLVED")
                                                && e.to().endsWith(
                                                                "OrdersRepository#findById(java.util.UUID)")),
                complete.toString());
        assertTrue(
                complete.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("REFERENCES")
                                                && e.to().endsWith("CrudRepository#findById(ID)")));
        var partial = inspect(List.of(), List.of());
        assertTrue(
                partial.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.status().equals("CANDIDATE")
                                                && e.to().contains("OrdersRepository#findById")));
    }

    private static Graph inspect(List<String> cp, List<String> testCp) {
        Graph g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        new Source(
                                                ":app",
                                                "main",
                                                "app/src/main/java/demo/Order.java",
                                                MAIN,
                                                cp,
                                                21),
                                        new Source(
                                                ":app",
                                                "test",
                                                "app/src/test/java/demo/OrdersTest.java",
                                                TEST,
                                                testCp,
                                                21,
                                                List.of(":app"))));
        Set<String> ids = new HashSet<>();
        for (Node node : g.nodes()) assertTrue(ids.add(node.id()));
        for (Edge e : g.edges()) {
            assertTrue(ids.contains(e.from()), e.toString());
            assertTrue(e.to().isEmpty() || ids.contains(e.to()), e.toString());
        }
        assertEquals(
                1, g.nodes().stream().filter(n -> n.name().equals("Orders.cancel(UUID)")).count());
        assertEquals(1, g.edges().stream().filter(e -> e.kind().equals("ROUTES_TO")).count());
        assertEquals(
                1,
                g.edges().stream()
                        .filter(
                                e ->
                                        e.kind().equals("TEST_REFERENCES")
                                                && e.to().contains("Orders#cancel("))
                        .count());
        var choices = g.edges().stream().filter(e -> e.kind().equals("MAY_DISPATCH_TO")).toList();
        assertEquals(2, choices.size());
        for (var edge : choices) {
            assertTrue(edge.detail().contains("conditional=true"));
            assertFalse(edge.detail().contains("auto=true"));
        }
        return g;
    }
}
