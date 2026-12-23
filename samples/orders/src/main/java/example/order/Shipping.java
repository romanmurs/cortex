package example.order;

import java.util.List;
import java.util.UUID;

interface Shipping {
    List<String> deliveryHistory(UUID orderId);
}
