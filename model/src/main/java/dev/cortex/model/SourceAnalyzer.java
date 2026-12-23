package dev.cortex.model;

import java.util.List;

@FunctionalInterface
public interface SourceAnalyzer {
    Graph analyze(List<Source> sources);
}
