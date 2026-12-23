package dev.cortex.engine;

import java.util.Map;

/** An expected application error, shared by CLI and MCP. */
public final class Problem extends RuntimeException {
    private final String code;
    private final Map<String, ?> info;

    public Problem(String code, String message) {
        this(code, message, Map.of());
    }

    public Problem(String code, String message, Map<String, ?> info) {
        super(message);
        this.code = code;
        this.info = info;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> body() {
        return Map.of("error", code, "message", getMessage(), "details", info);
    }
}
