package dev.cortex.model;

/** Evidence is the source location of the reference. An unknown target is the empty string. */
public record Edge(
        String from, String to, String kind, String status, String path, int line, String detail) {}
