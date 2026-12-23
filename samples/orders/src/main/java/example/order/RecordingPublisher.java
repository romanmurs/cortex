package example.order;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Profile("memory")
class RecordingPublisher implements EventPublisher {
    private final Set<UUID> cancelled = ConcurrentHashMap.newKeySet();

    @Override
    public void publish(UUID id) {
        cancelled.add(id);
    }
}
