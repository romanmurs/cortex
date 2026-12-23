package example.order;

import java.util.UUID;

interface EventPublisher {
    void publish(UUID id);
}
