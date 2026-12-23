"""Small Spring Batch probes for the two localized Java edits.

Compile only the requested method inside a minimal type-compatible model. These
checks cover behavior on sample values, not Spring wiring, unrelated changes,
or compilation of the whole application. Run only on reviewed patches inside a
sandbox. Compilation and Java execution each have a 10-second timeout.
"""

from pathlib import Path
import re
import subprocess
import tempfile

_TOKEN = re.compile(r'''//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[{}]''', re.S)


def _method(source: str, signature: str) -> str:
    """Extract one public method including its parameter names and braces."""
    match = re.search(signature + r"\s*\{", source)
    if not match:
        raise ValueError("Method signature missing")
    depth = 1
    for token in _TOKEN.finditer(source, match.end()):
        if token[0] == "{":
            depth += 1
        if token[0] == "}":
            depth -= 1
            if depth == 0:
                return source[match.start():token.end()]
    raise ValueError("Unclosed method body")


_PREAMBLE = """
import java.util.*;
import java.util.stream.Collectors;

class Checks {
    static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
"""

_DELIMITED = r"""
class DelimitedLineAggregator<T> {
    private String delimiter = ",";
    private String quoteCharacter = "";
    public void setDelimiter(String value) { this.delimiter = value; }
    public void setQuoteCharacter(String value) { this.quoteCharacter = value; }
    // METHOD
}

public class Probe extends Checks {
    static void verify(String name, String quote, String delimiter, String expected, Object... fields) {
        DelimitedLineAggregator<Object> target = new DelimitedLineAggregator<>();
        target.setQuoteCharacter(quote);
        target.setDelimiter(delimiter);
        Object[] original = fields.clone();
        expect(expected.equals(target.doAggregate(fields)), name);
        expect(Arrays.equals(fields, original), name + " must preserve input");
    }

    public static void main(String[] args) {
        verify("standard quotes", "\"", ",", "\"a\"\"b\",\"c\"", "a\"b", "c");
        verify("adjacent quotes", "'", ";", "'''''';'';'12'", "''", "", 12);
        verify("disabled", "", ";;", "A\"B;;;;42", "A\"B", "", 42);
        verify("empty record", "\"", ";", "");
        verify("delimiter within field", "\"", "|", "\"1|2\"|\"3\"", "1|2", 3);
        verify("regex metacharacters", "$.", " / ", "$.x$.$.y$.$.$. / $.z$.", "x$.y$.", "z");
        verify("complete quote tokens", "xx", ":", "xxAxxxxBxCxx:xxxx", "AxxBxC", "");
        verify("numeric string conversion", "1", ",", "11121", 12);
    }
}
"""

_SEPARATOR = r"""
@interface Nullable {}

class StringUtils {
    static int countOccurrencesOf(String value, String target) {
        if (value == null || target == null || target.isEmpty()) return 0;
        int n = 0;
        for (int i = value.indexOf(target); i >= 0; i = value.indexOf(target, i + target.length())) n++;
        return n;
    }
    static boolean hasText(String value) { return value != null && !value.isBlank(); }
    static boolean hasLength(String value) { return value != null && !value.isEmpty(); }
}

class JsonRecordSeparatorPolicy {
    // METHOD
}

public class Probe extends Checks {
    public static void main(String[] args) {
        var policy = new JsonRecordSeparatorPolicy();
        expect(policy.isEndOfRecord("{\"msg\":\"}\"}"), "quoted closing brace");
        expect(policy.isEndOfRecord("{\"msg\":\"{\"}"), "quoted opening brace");
        expect(policy.isEndOfRecord(" \n\t{ \"a\": [ { \"k\": {} } ] }  \r\n"), "whitespace and nested objects");
        expect(policy.isEndOfRecord("{\"x\":\"say \\\"hello}\\\"\"}"), "escaped quotes");
        expect(policy.isEndOfRecord("{\"x\":\"a\\\\\",\"y\":\"{{\"}"), "double backslash closes string normally");
        expect(policy.isEndOfRecord("{\"x\":\"a\\\\\\\"}b\"}"), "odd backslash run escapes quote");
        expect(policy.isEndOfRecord("{}"), "empty object");
        expect(!policy.isEndOfRecord(null), "null");
        expect(!policy.isEndOfRecord("   "), "blank input");
        expect(!policy.isEndOfRecord("{\"x\":\"closed?}"), "unclosed string");
        expect(!policy.isEndOfRecord("{\"x\":{\"y\":1}"), "unclosed outer object");
        expect(!policy.isEndOfRecord("{\"x\":1}}"), "extra closing brace");
        expect(!policy.isEndOfRecord("{} \n {}"), "multiple objects");
        expect(!policy.isEndOfRecord("prefix {}"), "leading text");
        expect(!policy.isEndOfRecord("{} suffix"), "trailing text");
        expect(!policy.isEndOfRecord("[{}]"), "top-level array");
        expect(!policy.isEndOfRecord("}{"), "wrong order");
    }
}
"""

_DIR = "spring-batch-infrastructure/src/main/java/org/springframework/batch/infrastructure/item/file/"
_CASES = {
    "b3": (
        _DIR + "transform/DelimitedLineAggregator.java",
        r"public\s+String\s+doAggregate\s*\(\s*(?:final\s+)?Object\s*\[\s*\]\s*\w+\s*\)",
        _DELIMITED,
    ),
    "b4": (
        _DIR + "separator/JsonRecordSeparatorPolicy.java",
        r"public\s+boolean\s+isEndOfRecord\s*\(\s*(?:@Nullable\s+)?(?:final\s+)?String\s+\w+\s*\)",
        _SEPARATOR,
    ),
}


def check(task_id: str, root: Path) -> tuple[bool, str]:
    """Run the independent edit probe and return a verdict and short reason."""
    if task_id not in _CASES:
        raise ValueError(f"No edit probe for {task_id}")
    name, signature, harness = _CASES[task_id]
    try:
        method = _method((root / name).read_text(encoding="utf-8"), signature)
    except (ValueError, FileNotFoundError) as error:
        return False, str(error)

    with tempfile.TemporaryDirectory(prefix="cortex-batch-") as directory:
        java = Path(directory) / "Probe.java"
        java.write_text(_PREAMBLE + harness.replace("// METHOD", method), encoding="utf-8")
        for cmd in (["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", ".", "Probe.java"],
                    ["java", "-Xmx64m", "-classpath", ".", "Probe"]):
            try:
                result = subprocess.run(cmd, cwd=directory, timeout=10, capture_output=True, text=True)
            except subprocess.TimeoutExpired:
                return False, f"{cmd[0]} timed out"
            if result.returncode:
                return False, f"{cmd[0]} failed: {result.stderr[:380].strip()}"
        return True, "Behavior checks passed"
