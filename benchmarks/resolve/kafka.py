"""JDK-only probes for reviewed Spring Kafka changes.

Compile just the requested method with small doubles for producer configuration
and backoff state. These tests cover the calculations, not a Kafka broker,
Spring lifecycle, or compilation of the full module. Run in an isolated sandbox.
"""

from pathlib import Path
import re
import subprocess
import tempfile


_TIMEOUT = r"""
class ProducerConfig {
    static final String DELIVERY_TIMEOUT_MS_CONFIG = "delivery.timeout.ms";
    static int defaultMs;
    static ProducerConfig configDef() { return new ProducerConfig(); }
    Map<String, Object> defaultValues() {
        return Map.of(DELIVERY_TIMEOUT_MS_CONFIG, defaultMs);
    }
}
class KafkaUtils {
    /* METHOD */
}
class Probe {
    static void expect(Object property, long buffer, long min, long expected) {
        Map<String, Object> config = property == null ? Map.of() : Map.of("delivery.timeout.ms", property);
        long value = KafkaUtils.determineSendTimeout(config, buffer, min).toMillis();
        if (value != expected)
            throw new AssertionError("timeout mismatch for " + property + ": " + value + " != " + expected);
    }
    public static void main(String[] args) {
        ProducerConfig.defaultMs = 37123;
        expect(" \t125\t ", 25, 30, 150);
        expect(" -3 ", 27, 0, 37150);
        expect(-5, 2, 0, 37125);
        expect(0, 7, 0, 7);
        expect(" 0 ", 17, 100, 100);
        expect(22L, 4, 25, 26);
        expect("33", 2, 50, 50);
        expect("2147483648", 1, 0, 2147483649L);
        ProducerConfig.defaultMs = 15950;
        expect("  ", 13, 0, 15963);
        expect("wrong", 5, 20000, 20000);
        expect("1 2", 17, 0, 15967);
        expect(null, 50, 0, 16000);
        expect(false, 0, 0, 15950);
        expect(Long.MIN_VALUE, 50, 0, 16000);
        System.out.println("PASS");
    }
}
"""

_BACKOFF = r"""
class ExponentialBackOff {
    static final long DEFAULT_MAX_ELAPSED_TIME = Long.MAX_VALUE;
    long initial, cap, jitter, result = -1;
    double factor;
    long getInitialInterval() { return initial; }
    long getMaxInterval() { return cap; }
    long getJitter() { return jitter; }
    double getMultiplier() { return factor; }
    void setMaxElapsedTime(long value) { result = value; }
}
class ExponentialBackOffWithMaxRetries extends ExponentialBackOff {
    private final int maxRetries;
    ExponentialBackOffWithMaxRetries(int n) { this.maxRetries = n; }
    public int getMaxRetries() { return maxRetries; }
    @Override public void setMaxElapsedTime(long value) { throw new IllegalStateException(); }
    /* METHOD */
    long calculate() { calculateMaxElapsed(); return result; }
}
class Probe {
    static long LIMIT = Long.MAX_VALUE;
    static void expect(int n, long first, long cap, double factor, long jitter, long wanted) {
        var policy = new ExponentialBackOffWithMaxRetries(n);
        policy.initial = first;
        policy.cap = cap;
        policy.factor = factor;
        policy.jitter = jitter;
        long result = policy.calculate();
        if (result != wanted)
            throw new AssertionError("elapsed mismatch for " + n + " intervals of " + first
                + " at factor " + factor + ": " + result + " != " + wanted);
    }
    public static void main(String[] args) {
        expect(2, 4_000_000_000_000_000_000L, LIMIT, 2, 0, LIMIT);
        expect(2, LIMIT / 2 + 1, LIMIT / 2 + 1, 1, 0, LIMIT);
        expect(4, 4_000_000_000_000_000_000L, LIMIT, 1, 0, LIMIT);
        expect(5, 1_000_000_000_000_000_000L, 3_000_000_000_000_000_000L, 2, 0, LIMIT);
        expect(2, 3_000_000_000_000_000_000L, LIMIT, 2, 0, 9_000_000_000_000_000_000L);
        expect(4, 3, 100, 1.5, 0, 22);
        expect(5, 10, 25, 2, 0, 105);
        expect(3, 1000, 30, 1.2, 0, 90);
        expect(0, 100, 300, 2, 1, 0);
        expect(-1, 100, 300, 2, 0, 0);
        expect(1, 500, 300, 2, 0, 300);
        expect(4, 10, 100, 2, 1, LIMIT);
        expect(3, 0, 100, 2, 0, 0);
        expect(Integer.MAX_VALUE, 3, 30, 1, 0, 3L * Integer.MAX_VALUE);
        System.out.println("PASS");
    }
}
"""

_TASKS = {
    "k3": ("KafkaUtils.java", "determineSendTimeout", _TIMEOUT),
    "k4": ("ExponentialBackOffWithMaxRetries.java", "calculateMaxElapsed", _BACKOFF),
}


def _method(source: str, name: str) -> str:
    """Extract one method from these two pinned classes, ignoring non-code braces."""
    signature = re.search(
        rf"(?m)^[ \t]*(?:private\s+void|public\s+static\s+Duration)\s+{name}\s*\([^)]*\)\s*\{{",
        source,
    )
    if not signature:
        raise ValueError(f"Expected original {name} declaration")
    depth = 1
    tokens = re.compile(r'''//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[{}]''', re.S)
    for token in tokens.finditer(source, signature.end()):
        if token[0] == "{":
            depth += 1
        elif token[0] == "}":
            depth -= 1
            if depth == 0:
                return source[signature.start():token.end()]
    raise ValueError(f"Unclosed {name} declaration")


def check(task_id: str, root: Path) -> tuple[bool, str]:
    filename, method, template = _TASKS[task_id]
    target = Path(root) / "spring-kafka/src/main/java/org/springframework/kafka/support" / filename
    try:
        source = target.read_text(encoding="utf-8")
        imports = re.findall(r"(?m)^\s*import\s+(?:static\s+)?java\.[\w.*]+;", source)
        code = "\n".join(imports) + "\n" + template.replace("/* METHOD */", _method(source, method))
        with tempfile.TemporaryDirectory(prefix="cortex-kafka-") as directory:
            (Path(directory) / "Probe.java").write_text(code, encoding="utf-8")
            for cmd in [
                ["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", ".", "Probe.java"],
                ["java", "-Xmx64m", "-classpath", ".", "Probe"],
            ]:
                result = subprocess.run(cmd, cwd=directory, capture_output=True, timeout=10,
                                        encoding="utf-8", errors="replace")
                if result.returncode:
                    return False, (result.stderr or result.stdout or f"{cmd[0]} failed").strip()[:500]
            if result.stdout.strip() != "PASS":
                return False, "Probe did not complete"
            return True, "14 behavioral cases passed"
    except (OSError, ValueError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)[:500]
