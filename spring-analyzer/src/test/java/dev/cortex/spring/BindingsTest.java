package dev.cortex.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class BindingsTest {
    private static Source source(String file, String text) {
        return new Source(":", "main", "src/main/java/" + file + ".java", text, List.of(), 17);
    }

    @Test
    void resolvesGenericUsePerReceiverAndSharesDeclaration() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        source(
                                                "org/springframework/data/repository/CrudRepository",
                                                """
                                                package org.springframework.data.repository;
                                                public interface CrudRepository<T, ID> { T findById(ID id); }
                                                """),
                                        source(
                                                "Demo",
                                                """
                                                import org.springframework.data.repository.CrudRepository;
                                                interface Apples extends CrudRepository<String,Long> {}
                                                interface Pears extends CrudRepository<String,Long> {}
                                                class Demo {
                                                    void one(Apples a) { a.findById(1L); }
                                                    void two(Pears b) { b.findById(2L); }
                                                }
                                                """)));
        var links = g.edges().stream().filter(e -> e.kind().equals("CALLS")).toList();
        assertEquals(2, links.size());
        for (var link : links) {
            assertEquals("RESOLVED", link.status());
            assertTrue(
                    link.to()
                            .endsWith(
                                    (link.from().contains("#one(") ? "Apples" : "Pears")
                                            + "#findById(java.lang.Long)"));
            assertTrue(
                    g.edges().stream()
                            .anyMatch(
                                    e ->
                                            e.from().equals(link.to())
                                                    && e.to().contains("CrudRepository#findById(")
                                                    && e.kind().equals("REFERENCES")));
        }
    }

    @Test
    void qualifiedWildcardAndConditionsCannotBeGuessed() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        source(
                                                "Demo",
                                                """
                                                import org.springframework.web.bind.annotation.*;
                                                @RestController class Demo {
                                                    @GetMapping("/unproven") void get(){}
                                                }
                                                """),
                                        source(
                                                "Api",
                                                """
                                                import org.springframework.web.bind.annotation.RestController;
                                                import org.springframework.web.bind.annotation.RequestMapping;
                                                import org.springframework.web.bind.annotation.RequestMethod;
                                                @RestController class Api {
                                                    @RequestMapping(path="items",method={RequestMethod.GET, RequestMethod.PUT},headers="X-Key=123") void all(){}
                                                    @RequestMapping(path="items",method=RequestMethod.GET,headers="X-Key=456") void get(){}
                                                }
                                                """)));
        var endpoints = g.nodes().stream().filter(n -> n.kind().equals("ENDPOINT")).toList();
        assertEquals(3, endpoints.size(), g.toString());
        assertEquals(2, endpoints.stream().filter(n -> n.name().equals("GET /items")).count());
        assertFalse(g.toString().contains("X-Key=123"));
    }

    @Test
    void explicitModuleDependenciesAndTestScopesAreRespected() {
        var other =
                new Source(
                        ":app",
                        "main",
                        "app/src/main/java/api/Service.java",
                        "package api; public class Service { public void run(){} }",
                        List.of(),
                        21);
        var client =
                new Source(
                        ":web",
                        "main",
                        "web/src/main/java/Caller.java",
                        "class Caller { void invoke(api.Service s){ s.run(); }}",
                        List.of(),
                        21,
                        List.of(":app"));
        var g = new SpringAnalyzer().analyze(List.of(client, other));
        assertTrue(
                g.edges().stream()
                        .anyMatch(
                                e ->
                                        e.kind().equals("CALLS")
                                                && e.status().equals("RESOLVED")
                                                && e.to().equals(":app:main:api.Service#run()")));
    }

    @Test
    void constructorSelectionFactoryAndProfilesAreConservative() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        source(
                                                "Store",
                                                """
                                                import org.springframework.stereotype.Service;
                                                import org.springframework.context.annotation.Profile;
                                                import org.springframework.context.annotation.Bean;
                                                import org.springframework.context.annotation.Configuration;
                                                import org.springframework.beans.factory.annotation.Autowired;
                                                interface Store { void write(); }
                                                class Memory implements Store { public void write(){} }
                                                @Service @Profile("prod") class Database implements Store { public void write(){} }
                                                @Configuration class Config { @Bean Memory memory() { return new Memory(); } }
                                                @Service class Consumer {
                                                    Store store;
                                                    Consumer(){}
                                                    @Autowired Consumer(Store store) { this.store = store; }
                                                    void onEvent(){ store.write(); }
                                                }
                                                """)));
        var choices = g.edges().stream().filter(e -> e.kind().equals("MAY_DISPATCH_TO")).toList();
        assertEquals(2, choices.size());
        assertTrue(choices.stream().noneMatch(e -> e.detail().contains("auto=true")));
    }
}
