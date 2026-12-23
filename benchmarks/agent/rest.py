"""Small Petclinic REST probes for the two localized Java edits.

Compile only the requested method inside a minimal type-compatible model. These
checks cover behavior on sample values, not Spring/JPA wiring, unrelated changes,
or compilation of the whole application. Run only on reviewed patches inside a
sandbox. Compilation and Java execution each have a 10-second timeout.
"""

from pathlib import Path
import re
import subprocess
import tempfile

_MODEL = Path("src/main/java/org/springframework/samples/petclinic/model")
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

class Checks {
    static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
"""

_OWNER = """
class Pet {
    private String name;
    private Integer id;
    Pet(String name, Integer id) { this.name = name; this.id = id; }
    String getName() { return name; }
    void setName(String name) { this.name = name; }
    Integer getId() { return id; }
    boolean isNew() { return id == null; }
}

class Owner {
    private Set<Pet> pets = new LinkedHashSet<>();
    protected Set<Pet> getPetsInternal() { return pets; }
    // METHOD
}

public class Probe extends Checks {
    public static void main(String[] args) {
        Owner o = new Owner();
        Pet unnamed = new Pet(null, 1);
        Pet blank = new Pet("  ", 2);
        Pet young = new Pet("  Snow  Cat  ", null);
        Pet older = new Pet("Snow  Cat", 3);
        Pet last = new Pet("Pepper", 4);
        Set<Pet> initial = o.getPetsInternal();
        initial.addAll(List.of(unnamed, blank, young, last));
        List<Pet> before = List.copyOf(initial);

        expect(o.getPet(null, false) == null, "null query");
        expect(o.getPet("", false) == null, "empty query");
        expect(o.getPet("    ", true) == null, "blank query");
        expect(o.getPet(" snow  cAT ", false) == young, "trim and match new pet");
        expect(o.getPet("Snow  Cat", true) == null, "exclude new pet");
        expect(o.getPet("  pEppER", true) == last, "find saved pet after unnamed pet");
        expect(o.getPet("Snow Cat", false) == null, "preserve interior whitespace");
        expect(o.getPet("dog", false) == null, "unknown name");
        expect("  Snow  Cat  ".equals(young.getName()) && unnamed.getName() == null
               && "  ".equals(blank.getName()) && before.equals(List.copyOf(o.getPetsInternal())),
               "read must preserve data");
        initial.add(older);
        expect(o.getPet("snow  caT", true) == older, "continue after skipped duplicate");
    }
}
"""

_VET = """
class Specialty {
    private String name;
    Specialty(String name) { this.name = name; }
    String getName() { return name; }
    void setName(String name) { this.name = name; }
}

class Vet {
    private Set<Specialty> specialties = new LinkedHashSet<>();
    protected Set<Specialty> getSpecialtiesInternal() { return specialties; }
    // METHOD
}

public class Probe extends Checks {
    public static void main(String[] args) {
        Vet v = new Vet();
        Set<Specialty> original = v.getSpecialtiesInternal();
        expect(v.getSpecialties().isEmpty(), "empty list");
        Specialty a = new Specialty("anesthesia");
        Specialty b = new Specialty("Cardiology");
        Specialty c = new Specialty("radiology");
        Specialty d = new Specialty("Cardiology");
        Specialty missing = new Specialty(null);
        Specialty unknown = new Specialty(null);
        original.addAll(List.of(missing, c, b, unknown, a, d));
        List<Specialty> before = List.copyOf(original);
        List<Specialty> result = v.getSpecialties();
        expect(result.size() == 6 && new HashSet<>(result).equals(original), "keep every entry");
        expect(result.get(0) == a && result.get(3) == c, "case-insensitive order");
        expect(result.get(4).getName() == null && result.get(5).getName() == null,
               "unchanged null names last");
        expect(before.equals(List.copyOf(v.getSpecialtiesInternal())), "preserve source");
        try {
            result.set(0, c);
            throw new AssertionError("list is mutable");
        } catch (UnsupportedOperationException expected) {}
        original.clear();
        expect(result.size() == 6 && result.get(0) == a, "snapshot independent of source");
        original.addAll(List.of(missing, unknown));
        expect(v.getSpecialties().size() == 2, "all unnamed");
    }
}
"""

_CASES = {
    "rest3": (
        "Owner.java",
        r"public\s+Pet\s+getPet\s*\(\s*(?:final\s+)?String\s+\w+\s*,\s*(?:final\s+)?boolean\s+\w+\s*\)",
        _OWNER,
    ),
    "rest4": (
        "Vet.java",
        r"public\s+List\s*<\s*Specialty\s*>\s+getSpecialties\s*\(\s*\)",
        _VET,
    ),
}


def check(task_id: str, root: Path) -> tuple[bool, str]:
    """Run the independent edit probe and return a verdict and short reason."""
    if task_id not in _CASES:
        raise ValueError(f"No edit probe for {task_id}")
    name, signature, harness = _CASES[task_id]
    try:
        method = _method((root / _MODEL / name).read_text(encoding="utf-8"), signature)
    except (ValueError, FileNotFoundError) as error:
        return False, str(error)

    with tempfile.TemporaryDirectory(prefix="cortex-rest-") as directory:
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
