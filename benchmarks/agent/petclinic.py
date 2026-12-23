"""Behavioral checks for pc3/pc4, requiring Python 3.10+ and a JDK 21+.

The probes compile the candidate's class body, preserving Java imports and helpers.
The framework interfaces, repository and domain model are small stand-ins. They
test in-memory logic only. They do not exercise binding, persistence, the rest
of the build, or arbitrary new dependencies. Only run reviewed patches in a
sandbox. Temporary directories and a timeout are not a security boundary.
"""
from pathlib import Path
import re
import subprocess
import tempfile


_OWNER = Path("src/main/java/org/springframework/samples/petclinic/owner")
_FORMAT = r"""
class PetType {
    private String name;
    PetType(String name) {this.name = name;}
    String getName() {return name;}
    void setName(String name) {this.name = name;}
}
interface PetTypeRepository { java.util.List<PetType> findPetTypes(); }
interface Formatter<T> {
    String print(T obj, java.util.Locale locale);
    T parse(String text, java.util.Locale locale) throws java.text.ParseException;
}
class Probe {
    public static void main(String[] args) throws Exception {
        var empty = new PetType(null);
        var dog = new PetType("Dog");
        var cat = new PetType("Cat");
        var other = new PetType("cat");
        var types = java.util.List.of(empty, dog, cat, other);
        var formatter = new PetTypeFormatter(() -> types);
        var locale = java.util.Locale.ENGLISH;
        assert formatter.parse("Dog", locale) == dog : "ordinary lookup";
        assert formatter.parse("  cAt\t", locale) == cat : "whitespace, case and first result";
        assert formatter.parse("cat", locale) == cat : "first match has priority";
        assert formatter.parse("DOG", locale) == dog : "case insensitive";
        assert formatter.print(cat, locale).equals("Cat") : "preserve printed name";
        assert formatter.print(empty, locale).equals("<null>") : "preserve absent name printing";
        assert empty.getName() == null && other.getName().equals("cat")
            && dog.getName().equals("Dog") : "unchanged entries";
        for (String unknown : java.util.List.of("  Dolphin ", "CiT", "c at", "  ")) {
            try {
                formatter.parse(unknown, locale);
                throw new AssertionError("unknown pet type must fail");
            } catch (java.text.ParseException expected) {
                assert expected.getErrorOffset() == 0 : "error offset";
                assert expected.getMessage().equals("type not found: " + unknown)
                    : "preserve original input";
            }
        }
        System.out.println("pc3 OK");
    }
}
"""

_VALIDATE = r"""
interface Validator {
    void validate(Object target, Errors errors);
    boolean supports(Class<?> cls);
}
class StringUtils {
    static boolean hasText(String s) {return s != null && !s.isBlank();}
}
record Pet(String getName, boolean isNew, PetType getType, java.time.LocalDate getBirthDate) {}
class PetType {}
class Errors {
    final java.util.List<String> rejected = new java.util.ArrayList<>();
    void rejectValue(String field, String code, String message) {rejected.add(field + "/" + code);}
    void rejectValue(String field, String code) {rejectValue(field, code, "");}
}
class Probe {
    static void expect(String name, boolean fresh, boolean type, boolean date, String... expected) {
        var pet = new Pet(name, fresh, type ? new PetType() : null,
                          date ? java.time.LocalDate.of(2020,1,1) : null);
        var errors = new Errors();
        new PetValidator().validate(pet, errors);
        java.util.Collections.sort(errors.rejected);
        java.util.Arrays.sort(expected);
        assert errors.rejected.equals(java.util.Arrays.asList(expected))
          : "name " + name + " expected " + java.util.Arrays.toString(expected)
          + " got " + errors.rejected;
    }
    public static void main(String[] args) {
        String emoji = "\uD83D\uDC36";
        expect("A".repeat(30), true, true, true);
        expect("A".repeat(31), true, true, true, "name/size");
        expect(emoji.repeat(30), true, true, true);
        expect(emoji.repeat(31), true, true, true, "name/size");
        expect("я".repeat(29) + emoji, true, true, true);
        expect("x".repeat(29) + emoji + "z", false, true, true, "name/size");
        expect("e\u0301".repeat(16), false, true, true, "name/size");
        expect(null, true, false, false, "name/required", "type/required", "birthDate/required");
        expect(" \t ", true, true, true, "name/required");
        expect("Bob", false, false, true);
        expect("Bob", true, false, true, "type/required");
        expect("Bob", false, true, false, "birthDate/required");
        System.out.println("pc4 OK");
    }
}
"""

_CASES = {"pc3": ("PetTypeFormatter", _FORMAT), "pc4": ("PetValidator", _VALIDATE)}


def check(task_id: str, root: Path) -> tuple[bool, str]:
    cls, probe = _CASES[task_id]
    path = root / _OWNER / (cls + ".java")
    if not path.is_file():
        return False, "Production class missing"
    source = path.read_text(encoding="utf-8")
    declaration = re.search(r"(?m)^public\s+class\s+" + cls + r"\b", source)
    if not declaration:
        return False, "Could not extract " + cls
    imports = re.findall(r"(?m)^import\s+(?:static\s+)?java\.[^;]+;", source)
    program = "\n".join(imports) + "\n" + source[declaration.start():] + "\n" + probe
    with tempfile.TemporaryDirectory(prefix="cortex-pc-") as directory:
        unit = cls + ".java"
        (Path(directory) / unit).write_text(program, encoding="utf-8")
        for command in [
            ["javac", "-proc:none", "-encoding", "UTF-8", "--release", "21", "-cp", ".", unit],
            ["java", "-ea", "-Xmx64m", "-cp", ".", "Probe"],
        ]:
            try:
                result = subprocess.run(command, cwd=directory, text=True, capture_output=True,
                                        timeout=10, check=False)
            except subprocess.TimeoutExpired:
                return False, command[0] + " timed out"
            if result.returncode:
                message = (result.stderr or result.stdout).strip()
                return False, command[0] + " failed: " + message[:500]
        ok = result.stdout.strip() == task_id + " OK"
        return ok, "Behavioral probe passed" if ok else "Probe did not confirm success"
