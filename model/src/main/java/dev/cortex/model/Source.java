package dev.cortex.model;

import java.util.List;

/** A captured input. Modules use Gradle paths, source paths are workspace-relative. */
public record Source(
        String module,
        String sourceSet,
        String path,
        String content,
        List<String> classpath,
        int release,
        List<String> projectDependencies) {
    public Source(
            String module,
            String sourceSet,
            String path,
            String content,
            List<String> classpath,
            int release) {
        this(module, sourceSet, path, content, classpath, release, List.of());
    }
}
