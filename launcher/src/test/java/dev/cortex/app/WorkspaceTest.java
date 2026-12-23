package dev.cortex.app;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;

class WorkspaceTest {
    @TempDir Path temp;

    private void file(String path, String content) throws Exception {
        Path p = temp.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    @Test
    void tracksInputsSkipsIgnoredAndExternalFiles() throws Exception {
        file("a/src/main/java/A.java", "class A {}");
        file("a/src/test/java/ATest.java", "class ATest {}");
        file("b/src/main/java/Secret.java", "secret");
        file("b/.gitignore", "src/main/java/Sec*.java");
        file("build/src/main/java/Hidden.java", "");
        file("secret", "no");
        Files.createSymbolicLink(temp.resolve("a/src/main/java/Link.java"), temp.resolve("secret"));
        var workspace = new Workspace(temp, null);
        var s = workspace.capture(true);
        assertEquals(2, s.sources().size());
        assertEquals(":a", s.sources().getFirst().module());
        assertEquals(s.inputs(), workspace.capture(false).inputs());
        file("a/src/main/java/A.java", "class B {}");
        assertNotEquals(s.fingerprint(), workspace.capture(true).fingerprint());
    }

    @Test
    void explicitManifestControlsReleaseAndModuleVisibility() throws Exception {
        file("src/main/java/A.java", "class A {}");
        file(
                "modules.json",
                """
                [{"module":":app","sourceSet":"main","sourceRoots":["src/main/java"],
                  "javaVersion":17,"classpath":[],"projectDependencies":[":api"]}]
                """);
        var input =
                new Workspace(temp, temp.resolve("modules.json"))
                        .capture(true)
                        .sources()
                        .getFirst();
        assertEquals(17, input.release());
        assertEquals(":app", input.module());
        assertEquals(":api", input.projectDependencies().getFirst());
    }

    @Test
    void rejectsExternalSourceRoots() throws Exception {
        file(
                "invalid.json",
                """
                [{"module":":app","sourceSet":"main","sourceRoots":["../"],"javaVersion":17}]
                """);
        assertThrows(
                IllegalArgumentException.class,
                () -> new Workspace(temp, temp.resolve("invalid.json")).capture(true));
    }
}
