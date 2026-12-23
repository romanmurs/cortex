"""Behavioral probes for the pinned RealWorld tasks.

Compile the target class body in isolation with only its JDK imports. Stand-ins
cover its unrelated dependencies and Page's generated no-arg constructor. This
checks the specified logic, not the Spring build or Lombok integration. Execute
reviewed changes in a sandbox. The temporary directory alone provides no isolation.
"""

import re
import subprocess
import tempfile
from pathlib import Path


_ARTICLE = """
class Tag { Tag(String text) {} }
class DateTime {}
class Util {
    static boolean isEmpty(String s) { return s == null || s.isEmpty(); }
}
class Probe {
    static void expect(String title, String wanted) {
        String actual = Article.toSlug(title);
        if (!wanted.equals(actual))
            throw new AssertionError("slug mismatch for " + title + " / expected " + wanted + " / got " + actual);
    }
    public static void main(String[] args) {
        expect("---Tea --, &--Coffee?? ", "tea-coffee");
        expect(" a new   title 2. ", "a-new-title-2");
        expect("ПРИВЕТ --МИР 中文：标题", "привет-мир-中文-标题");
        expect("...--- &  ", "");
        expect("What?The.hell,w", "what-the-hell-w");
        expect("old_title+77", "old_title+77");
        expect("", "");
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
        expect("TITLE IN ISTANBUL", "title-in-istanbul");
        System.out.println("PASS");
    }
}
"""

_PAGE = """
class Probe {
    static void expect(Page p, int offset, int limit) throws Exception {
        var o = Page.class.getDeclaredField("offset");
        var l = Page.class.getDeclaredField("limit");
        o.setAccessible(true);
        l.setAccessible(true);
        if (o.getInt(p) != offset || l.getInt(p) != limit)
            throw new AssertionError("page mismatch / expected " + offset + "," + limit +
                " / got " + o.getInt(p) + "," + l.getInt(p));
    }
    public static void main(String[] args) throws Exception {
        expect(new Page(4, 51), 4, 50);
        expect(new Page(10, 0), 10, 1);
        expect(new Page(-1, -3), 0, 20);
        expect(new Page(), 0, 20);
        expect(new Page(9, 50), 9, 50);
        expect(new Page(42, 17), 42, 17);
        expect(new Page(-24, Integer.MAX_VALUE), 0, 50);
        expect(new Page(Integer.MAX_VALUE, Integer.MIN_VALUE), Integer.MAX_VALUE, 20);
        System.out.println("PASS");
    }
}
"""


def _isolated_source(source: str, name: str) -> str:
    imports = re.findall(r"(?m)^\s*import\s+(?:static\s+)?java\.[\w.*]+;", source)
    declaration = re.search(rf"\bpublic\s+class\s+{name}\s*\{{", source)
    if not declaration:
        raise ValueError(f"Missing expected {name} declaration")
    body = source[declaration.end():]
    if name == "Page" and "@NoArgsConstructor" in source and not re.search(r"\bPage\s*\(\s*\)", body):
        body = "public Page() {}\n" + body
    return "\n".join(imports) + "\n" + declaration.group() + body


def check(task_id: str, root: Path) -> tuple[bool, str]:
    """Run isolated Java assertions. The caller separately verifies the change set."""
    file, probe = {
        "rw3": ("core/article/Article.java", _ARTICLE),
        "rw4": ("application/Page.java", _PAGE),
    }[task_id]
    target = Path(root) / "src/main/java/io/spring" / file
    try:
        source = _isolated_source(target.read_text(encoding="utf-8"), target.stem)
        with tempfile.TemporaryDirectory(prefix="cortex-realworld-") as directory:
            (Path(directory) / target.name).write_text(source + "\n" + probe, encoding="utf-8")
            for cmd in [
                ["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", ".", target.name],
                ["java", "-Xmx64m", "-classpath", ".", "Probe"],
            ]:
                result = subprocess.run(cmd, cwd=directory, capture_output=True, timeout=10,
                                        encoding="utf-8", errors="replace")
                if result.returncode:
                    return False, (result.stderr or result.stdout or f"{cmd[0]} failed").strip()[:500]
            if result.stdout.strip() != "PASS":
                return False, "Probe did not complete"
            return True, "8 behavioral cases passed"
    except (OSError, ValueError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)[:500]
