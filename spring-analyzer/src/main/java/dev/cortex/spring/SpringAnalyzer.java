package dev.cortex.spring;

import dev.cortex.java.JavaAnalyzer;
import dev.cortex.model.*;

import java.util.List;

/** Adds Spring declarations to the Java graph without loading application classes. */
public final class SpringAnalyzer implements SourceAnalyzer {
    @Override
    public Graph analyze(List<Source> sources) {
        return new JavaAnalyzer(SpringFacts::new).analyze(sources);
    }
}
