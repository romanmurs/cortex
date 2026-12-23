package dev.cortex.model;

public record Diagnostic(String code, String path, int line, String message) {}
