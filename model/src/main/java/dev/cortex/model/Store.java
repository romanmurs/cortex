package dev.cortex.model;

import java.util.List;
import java.util.Optional;

public interface Store extends AutoCloseable {
    void publish(Snapshot snapshot);

    Optional<Snapshot> read();

    List<String> search(String snapshotId, String query, int limit);

    @Override
    default void close() {}
}
