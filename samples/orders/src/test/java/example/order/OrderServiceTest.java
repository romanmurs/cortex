package example.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;

class OrderServiceTest {
    @Test
    void repeatedCancellationPublishesOnce() {
        var id = UUID.randomUUID();
        var orders = mock(OrdersRepository.class);
        when(orders.findById(id)).thenReturn(Optional.of(new Order(id)));
        var events = new ArrayList<UUID>();
        var service = new OrderService(orders, events::add);
        service.cancel(id);
        service.cancel(id);
        assertEquals(java.util.List.of(id), events);
    }
}
