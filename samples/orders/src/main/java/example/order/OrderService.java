package example.order;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
class OrderService {
    private final OrdersRepository orders;
    private final EventPublisher events;

    OrderService(OrdersRepository orders, EventPublisher events) {
        this.orders = orders;
        this.events = events;
    }

    @Transactional
    public void cancel(UUID id) {
        Order order = orders.findById(id).orElseThrow();
        if (order.cancel()) {
            events.publish(id);
        }
    }
}
