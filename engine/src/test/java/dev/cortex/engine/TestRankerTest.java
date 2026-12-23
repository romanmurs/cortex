package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.Node;
import dev.cortex.model.Source;

import org.junit.jupiter.api.Test;

import java.util.*;

class TestRankerTest {
    private static final Node OPEN = node("METHOD", "Gate.open()");
    private static final Node CLOCK = node("METHOD", "Clock.now()");

    private static Node node(String kind, String name) {
        return new Node(name, kind, name, ":app", name.split("\\.")[0] + ".java", 1, Map.of());
    }

    @Test
    void directHandlerReferenceAndScenarioOutsideSearchHitsBeatSharedHelper() {
        var route =
                new Node(
                        "r",
                        "ENDPOINT",
                        "POST /gate",
                        ":app",
                        OPEN.path(),
                        1,
                        Map.of("handler", OPEN.id()));
        var direct = node("TEST", "SystemTest.opens()");
        var scenario = node("TEST", "GateIntegrationTests.openExpiredPass()");
        var unrelated = node("TEST", "ClockTest.utc()");
        var other = node("TEST", "GateIntegrationTests.openValidPass()");
        var references =
                Map.of(
                        direct,
                        "reference to Gate.open() RESOLVED",
                        unrelated,
                        "reference to Clock.now() RESOLVED");

        var result =
                TestRanker.rank(
                        "open expired pass",
                        route,
                        Set.of(route, CLOCK, OPEN),
                        references,
                        List.of(unrelated, other),
                        List.of(other, unrelated, scenario, direct),
                        Map.of());

        assertEquals(direct, result.firstEntry().getKey());
        assertEquals(references.get(direct), result.get(direct));
        assertEquals(scenario, List.copyOf(result.keySet()).get(1));
        assertEquals("name match", result.get(scenario));
    }

    @Test
    void testBodyCanDistinguishScenariosWithoutBorrowingAdjacentSource() {
        String first = "void a() { open(validPass); }";
        String second = "void b() { open(expiredPass); }";
        var source = new Source(":app", "test", "GateTest.java", first + second, List.of(), 21);
        var a =
                new Node(
                        "a",
                        "TEST",
                        "GateTest.a()",
                        ":app",
                        source.path(),
                        1,
                        Map.of("sourceStart", "0", "sourceEnd", Integer.toString(first.length())));
        var b =
                new Node(
                        "b",
                        "TEST",
                        "GateTest.b()",
                        ":app",
                        source.path(),
                        1,
                        Map.of(
                                "sourceStart",
                                Integer.toString(first.length()),
                                "sourceEnd",
                                Integer.toString(source.content().length())));
        var result =
                TestRanker.rank(
                        "expired pass",
                        OPEN,
                        Set.of(OPEN),
                        Map.of(),
                        List.of(a),
                        List.of(a, b),
                        Map.of(source.path(), source));

        assertEquals(b, result.firstEntry().getKey());
        assertEquals("name match", result.get(b));
    }

    @Test
    void keywordsAloneCannotIntroduceUnrelatedTestsOrTestsFromAnotherModule() {
        var otherModule =
                new Node("other", "TEST", "GateTest.open()", ":lib", "GateTest.java", 1, Map.of());
        var unrelated = node("TEST", "ValveTest.open()");
        var hits = List.of(otherModule, unrelated, OPEN);
        assertTrue(
                TestRanker.rank("open", OPEN, Set.of(OPEN), Map.of(), hits, hits, Map.of())
                        .isEmpty());
    }

    @Test
    void limitsStableTiesAndPrefersMatchingScenarioAmongDirectReferences() {
        var tests = new ArrayList<Node>();
        var references = new HashMap<Node, String>();
        for (String name : List.of("five", "two", "three", "one", "four", "expiredPass")) {
            var test = node("TEST", "GateTest." + name + "()");
            tests.add(test);
            references.put(test, "reference to Gate.open() RESOLVED");
        }
        var result =
                TestRanker.rank(
                        "expired_pass", OPEN, Set.of(OPEN), references, List.of(), tests, Map.of());
        assertEquals(4, result.size());
        assertEquals("GateTest.expiredPass()", result.firstEntry().getKey().name());
        var reversed =
                TestRanker.rank(
                        "expired_pass",
                        OPEN,
                        Set.of(OPEN),
                        references,
                        List.of(),
                        tests.reversed(),
                        Map.of());
        assertEquals(List.copyOf(result.keySet()), List.copyOf(reversed.keySet()));
    }
}
