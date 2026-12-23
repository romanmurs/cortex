package dev.cortex.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class DetailTest {
    @Test
    void mapsAnnotationAndMethodToTheirOwnLines() {
        var g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        new Source(
                                                ":",
                                                "main",
                                                "src/main/java/Foo.java",
                                                """
                                                import org.springframework.web.bind.annotation.RestController;
                                                import org.springframework.web.bind.annotation.GetMapping;
                                                import org.springframework.transaction.annotation.Transactional;
                                                @RestController class Foo {
                                                    @GetMapping("/orders")
                                                    void submit() { this.start(); }
                                                    @Transactional(readOnly = true)
                                                    void start() {}
                                                }
                                                """,
                                                List.of(),
                                                21)));
        var method =
                g.nodes().stream()
                        .filter(n -> n.name().equals("Foo.submit()"))
                        .findFirst()
                        .orElseThrow();
        assertEquals(6, method.line());
        assertEquals(
                5,
                g.nodes().stream()
                        .filter(n -> n.kind().equals("ENDPOINT"))
                        .findFirst()
                        .orElseThrow()
                        .line());
        assertTrue(
                g.diagnostics().stream().anyMatch(d -> d.code().equals("TRANSACTION_SELF_CALL")));
    }

    @Test
    void aSingleImplementationCanBeFollowedUnlessConditional() {
        String code =
                """
                import org.springframework.stereotype.Service;
                import org.springframework.context.annotation.Profile;
                interface Sender { void send(); }
                @Service %s class Concrete implements Sender { public void send(){} }
                @Service class Consumer {
                    final Sender sender;
                    Consumer(Sender s){ sender = s; }
                    void run(){ sender.send(); }
                }
                """;
        for (String marker : List.of("", "@Profile(\"live\")")) {
            var g =
                    new SpringAnalyzer()
                            .analyze(
                                    List.of(
                                            new Source(
                                                    ":",
                                                    "main",
                                                    "src/main/java/Sender.java",
                                                    code.formatted(marker),
                                                    List.of(),
                                                    21)));
            var dispatch =
                    g.edges().stream()
                            .filter(e -> e.kind().equals("MAY_DISPATCH_TO"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(marker.isEmpty(), dispatch.detail().contains("auto=true"));
        }
    }
}
