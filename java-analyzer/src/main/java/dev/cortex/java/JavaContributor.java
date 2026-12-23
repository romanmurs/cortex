package dev.cortex.java;

/** Invoked once per source set while its compiler bindings are still live. */
public interface JavaContributor {
    void contribute(JavaContext scope);

    /** Return true when the contributor supplied a more specific target for this call. */
    default boolean onCall(JavaContext scope, JavaContext.Call call) {
        return false;
    }
}
