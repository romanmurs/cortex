"""Compile the three reviewed RealWorld files in isolation, using small Lombok/Joda doubles.

Run in a sandbox. The benchmark driver checks the changed paths separately.
"""
import json
from pathlib import Path
import re
import subprocess
import tempfile


_PAGES = r"""
import io.spring.Util;
import io.spring.application.*;
import io.spring.application.CursorPager.Direction;

public class Probe {
    static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    public static void main(String[] args) throws Exception {
        expect(Util.class.getMethod("normalizePageLimit", int.class).getReturnType() == int.class,
            "normalizePageLimit must return int");
        expect(Page.class.getMethod("getNextOffset").getReturnType() == int.class, "getNextOffset type");
        Page empty = new Page();
        expect(empty.getLimit() == 20 && empty.getOffset() == 0 && empty.getNextOffset() == 20,
            "default page");
        CursorPageParameter<String> blank = new CursorPageParameter<>();
        expect(blank.getLimit() == 20 && blank.getQueryLimit() == 21, "default cursor limit");
        int max = Integer.MAX_VALUE;
        int[][] cases = {{Integer.MIN_VALUE,20},{-2,20},{0,20},{1,1},{17,17},{20,20},{51,51},
                         {99,99},{100,100},{101,100},{999,100},{1001,100},{max,100}};
        for (int[] pair : cases) {
            int input = pair[0], wanted = pair[1];
            expect(Util.normalizePageLimit(input) == wanted, "utility limit " + input);
            for (int offset : new int[]{Integer.MIN_VALUE,-1,0,9,max-wanted-1,max-wanted,max-wanted+1,max}) {
                Page p = new Page(offset, input);
                int start = Math.max(offset, 0);
                int next = (int)Math.min((long)start + wanted, max);
                String label = "offset " + offset + ", size " + input;
                expect(p.getNextOffset() == next && p.getNextOffset() == next, "next " + label);
                expect(p.getOffset() == start && p.getLimit() == wanted, "page " + label);
            }
            for (Direction direction : Direction.values()) {
                for (Object cursor : new Object[]{null, new Object()}) {
                    var p = new CursorPageParameter<>(cursor, input, direction);
                    expect(p.getCursor() == cursor && p.getDirection() == direction
                        && p.isNext() == (direction == Direction.NEXT), "cursor state");
                    expect(p.getQueryLimit() == wanted + 1 && p.getLimit() == wanted, "cursor " + input);
                }
            }
        }
        expect(Util.isEmpty(null) && Util.isEmpty("") && !Util.isEmpty(" "), "isEmpty changed");
        System.out.println("PASS");
    }
}
"""

_TAGS = r"""
import io.spring.Util;
import io.spring.core.article.*;
import java.util.*;
import org.joda.time.DateTime;

public class Probe {
    static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    static void verify(Article article, List<String> expected, DateTime created) {
        expect(article.getTags() != null, "null tag list");
        var names = new ArrayList<String>();
        for (Tag tag : article.getTags()) {
            UUID.fromString(tag.getId());
            names.add(tag.getName());
        }
        expect(names.equals(expected), "tag order or normalization: " + names);
        UUID.fromString(article.getId());
        expect(article.getCreatedAt() != null && article.getCreatedAt() == article.getUpdatedAt()
            && (created == null || article.getCreatedAt() == created), "article timestamps");
        expect("A title".equals(article.getTitle()) && "a-title".equals(article.getSlug())
            && "description".equals(article.getDescription()) && "body".equals(article.getBody())
            && "author".equals(article.getUserId()), "other article fields");
    }
    static void article(List<String> input, String... names) {
        var before = input == null ? null : new ArrayList<>(input);
        var created = new DateTime();
        verify(new Article("A title", "description", "body", input, "author"), List.of(names), null);
        expect(Objects.equals(input, before), "input mutated by short constructor");
        verify(new Article("A title", "description", "body", input, "author", created), List.of(names), created);
        expect(Objects.equals(input, before), "input mutated by dated constructor");
    }
    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        for (String invalid : new String[]{null, "", "   ", "\r\n\t"}) {
            expect(Util.normalizeTag(invalid) == null, "invalid value in utility");
            try {
                new Tag(invalid);
                throw new AssertionError("invalid tag accepted");
            } catch (IllegalArgumentException expected) {}
        }
        String[][] cases = {{" \tI/O  TEST \r","i/o  test"},{"  ЖУК!","жук!"},{" C++ ","c++"},
                            {"\u2003ABC\u2003","\u2003abc\u2003"},{" two\twords ","two\twords"}};
        for (String[] pair : cases) {
            expect(pair[1].equals(Util.normalizeTag(pair[0])), "normalization " + pair[0]);
            Tag tag = new Tag(pair[0]);
            expect(pair[1].equals(tag.getName()), "standalone tag " + pair[0]);
            UUID.fromString(tag.getId());
            expect(!tag.getId().equals(new Tag(pair[0]).getId()), "tag ID reuse");
        }
        article(null);
        article(List.of());
        article(Arrays.asList(null, " ", "\t", null));
        article(new ArrayList<>(Arrays.asList(" Z ", null, "I", "a", "", "i ", "z", "Б", "  б")),
            "z", "i", "a", "б");
        article(List.of("C++", " P  Q ", "p q", "c++", "P  Q", "I/O"), "c++", "p  q", "p q", "i/o");
        expect(Util.isEmpty(null) && Util.isEmpty("") && !Util.isEmpty(" "), "isEmpty changed");
        System.out.println("PASS");
    }
}
"""

_FIELDS = {
    "Page": "int offset,int limit",
    "CursorPageParameter": "int limit,T cursor,Direction direction",
    "Tag": "String id,String name",
    "Article": ("String userId,String id,String slug,String title,String description,String body,"
                "List<Tag> tags,DateTime createdAt,DateTime updatedAt"),
}


def _delombok(name: str, source: str) -> str:
    """Supply only accessors/constructors used by the pinned classes and the probes."""
    if name not in _FIELDS:
        return source
    members = []
    if "@NoArgsConstructor" in source and not re.search(rf"\bpublic\s+{name}\s*\(\s*\)", source):
        members.append(f"public {name}() {{}}")
    for field in _FIELDS[name].split(","):
        kind, var = field.split()
        getter = "get" + var[0].upper() + var[1:]
        if ("@Data" in source or "@Getter" in source) and not re.search(
            rf"\b{getter}\s*\(\s*\)\s*\{{", source
        ):
            members.append(f"public {kind} {getter}() {{return {var};}}")
    if name == "CursorPageParameter" and "@Data" in source and not re.search(
        r"\bvoid\s+setDirection\s*\(", source
    ):
        members.append("public void setDirection(Direction d) {direction=d;}")
    if name == "Tag" and "@EqualsAndHashCode" in source and not re.search(r"\bboolean\s+equals\s*\(", source):
        members.extend([
            "public boolean equals(Object o) {return o instanceof Tag t && java.util.Objects.equals(name,t.name);}",
            "public int hashCode() {return java.util.Objects.hashCode(name);}",
        ])
    body, brace, tail = source.rpartition("}")
    if not brace:
        raise ValueError(f"Missing closing brace in {name}")
    return body + "\n" + "\n".join(members) + "\n}" + tail


def check(task_id: str, root: Path) -> tuple[bool, str]:
    """Compile only the requested files and run the matching behavioral checks."""
    try:
        cases = json.loads(Path(__file__).with_suffix(".json").read_text(encoding="utf-8"))
        task = next(item for item in cases if item["id"] == task_id)
        units = {"Probe.java": {"mr1": _PAGES, "mr2": _TAGS}[task_id]}
        for relative in task["files"]:
            path = Path(root) / relative
            units[path.name] = _delombok(path.stem, path.read_text(encoding="utf-8"))
        for annotation in ("Data", "Getter", "NoArgsConstructor", "EqualsAndHashCode"):
            units[annotation + ".java"] = (
                f"package lombok; public @interface {annotation} {{String[] of() default {{}};}}"
            )
        units["DateTime.java"] = "package org.joda.time; public class DateTime {}"
        units["CursorPager.java"] = (
            "package io.spring.application; public class CursorPager<T> {public enum Direction {PREV, NEXT}}"
        )
        with tempfile.TemporaryDirectory(prefix="cortex-mr-") as directory:
            (Path(directory) / "empty").mkdir()
            for filename, code in units.items():
                (Path(directory) / filename).write_text(code, encoding="utf-8")
            for cmd in (["javac", "-proc:none", "-encoding", "UTF-8", "--release", "21",
                         "-classpath", ".", "-sourcepath", "empty", "-d", ".", *units],
                        ["java", "-Xmx64m", "-classpath", ".", "Probe"]):
                result = subprocess.run(cmd, cwd=directory, capture_output=True, timeout=12,
                                        encoding="utf-8", errors="replace")
                if result.returncode:
                    return False, (result.stderr or result.stdout or f"{cmd[0]} failed").strip()[:500]
            if result.stdout.strip() != "PASS":
                return False, "Probe did not complete"
            return True, "Pagination boundaries passed" if task_id == "mr1" else "Tag normalization and order passed"
    except (OSError, ValueError, StopIteration, subprocess.TimeoutExpired) as exc:
        return False, str(exc)[:500] or f"Unknown case {task_id}"
