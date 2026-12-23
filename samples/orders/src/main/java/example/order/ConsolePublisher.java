package example.order;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@Profile("console")
class ConsolePublisher implements EventPublisher {
    @Override
    public void publish(UUID id) {
        System.out.println("Order cancelled " + id);
    }
}
