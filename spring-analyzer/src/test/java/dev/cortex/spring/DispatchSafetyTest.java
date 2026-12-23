package dev.cortex.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class DispatchSafetyTest {
    @Test
    void excludesCallsThroughOtherInstancesOrAmbiguousAssignments() {
        String code =
                """
                import org.springframework.stereotype.Service;
                import org.springframework.beans.factory.annotation.Autowired;
                interface Sender { void send(); }
                @Service class Sms implements Sender { public void send(){} }
                @Service class Client {
                    @Autowired Sender sender;
                    void a(){ this.sender.send(); }
                    void b(Client another){ another.sender.send(); }
                    void c(Sender sender){ sender.send(); }
                }
                """;
        Graph g =
                new SpringAnalyzer()
                        .analyze(
                                List.of(
                                        new Source(
                                                ":", "main", "Client.java", code, List.of(), 21)));
        var candidates =
                g.edges().stream().filter(e -> e.kind().equals("MAY_DISPATCH_TO")).toList();
        assertEquals(1, candidates.size());
        assertTrue(candidates.getFirst().from().endsWith("#a()"));
    }
}
