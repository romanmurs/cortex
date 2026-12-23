package dev.cortex.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class SpringAnalyzerTest {
    private static Source src(String file, String text) {
        String set = file.endsWith("Test") ? "test" : "main";
        return new Source(
                "shop", set, "src/" + set + "/java/shop/" + file + ".java", text, List.of(), 21);
    }

    private static Node named(Graph g, String name) {
        return g.nodes().stream()
                .filter(n -> n.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError(g));
    }

    @Test
    void controllerToRepositoryAndTestsWorkWithoutExternalLibraries() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        src(
                                                "Orders",
                                                """
                                                package shop;
                                                import org.springframework.web.bind.annotation.RestController;
                                                import org.springframework.web.bind.annotation.PostMapping;
                                                import org.springframework.web.bind.annotation.RequestMapping;
                                                import org.springframework.transaction.annotation.Transactional;
                                                import org.springframework.data.repository.CrudRepository;
                                                import java.util.UUID;
                                                @RestController @RequestMapping(path={"/orders","/v2/orders"})
                                                class Orders {
                                                    Service service;
                                                    @PostMapping("/{id}/cancel")
                                                    void cancel(UUID id) { service.cancel(id); }
                                                }
                                                class Service {
                                                    OrderRepository orders;
                                                    @Transactional(readOnly = true)
                                                    void cancel(UUID id) { orders.findById(id); }
                                                }
                                                interface OrderRepository extends CrudRepository<Orders,UUID> {}
                                                """),
                                        src(
                                                "ServiceTest",
                                                """
                                                package shop;
                                                import org.junit.jupiter.api.Test;
                                                class ServiceTest {
                                                    Service service;
                                                    @Test void twice() {
                                                        service.cancel(null);
                                                        service.cancel(null);
                                                    }
                                                }
                                                """)));
        assertEquals("ENDPOINT", named(g, "POST /orders/{id}/cancel").kind());
        assertEquals("ENDPOINT", named(g, "POST /v2/orders/{id}/cancel").kind());
        var m = named(g, "Service.cancel(UUID)");
        assertNotNull(m.attrs().get("transactional"));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.to().equals(m.id())
                                                && e.line() == 12
                                                && e.status().equals("RESOLVED")));
        assertEquals(
                2,
                g.edges().stream()
                        .filter(e -> e.kind().equals("TEST_REFERENCES") && e.to().equals(m.id()))
                        .count());
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.to().contains("OrderRepository#findById")
                                                && e.status().equals("CANDIDATE")));
    }

    @Test
    void dispatchDependsOnInjectionSiteAndIgnoresShadowing() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        src(
                                                "Service",
                                                """
                                                package shop;
                                                import org.springframework.stereotype.Service;
                                                import org.springframework.beans.factory.annotation.Qualifier;
                                                interface Sender { void send(); }
                                                @Service("kafka") class Kafka implements Sender { public void send(){} }
                                                @Service("smtp") class Smtp implements Sender { public void send(){} }
                                                @Service class Checkout {
                                                    private final Sender sender;
                                                    Checkout(@Qualifier("kafka") Sender gateway){ this.sender=gateway; }
                                                    void notifyUser(){ sender.send(); }
                                                    void test(Sender sender){ sender.send(); }
                                                }
                                                """)));
        var d = g.edges().stream().filter(e -> e.kind().equals("MAY_DISPATCH_TO")).toList();
        assertEquals(1, d.size(), g.toString());
        assertEquals(named(g, "Kafka.send()").id(), d.getFirst().to());
        assertEquals(named(g, "Checkout.notifyUser()").id(), d.getFirst().from());
        assertEquals("CANDIDATE", d.getFirst().status());
    }

    @Test
    void unsupportedAndDynamicRoutesAreNotTreatedAsStaticHttpPaths() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        src(
                                                "Handler",
                                                """
                                                package shop;
                                                import org.springframework.web.bind.annotation.RestController;
                                                import org.springframework.web.bind.annotation.GetMapping;
                                                @RestController class Handler {
                                                    @GetMapping("${secret}") void get(){}
                                                    @GetMapping("/" + PREFIX) void another(){}
                                                }
                                                """)));
        assertTrue(g.nodes().stream().noneMatch(n -> n.kind().equals("ENDPOINT")));
        assertFalse(g.diagnostics().isEmpty());
    }
}
