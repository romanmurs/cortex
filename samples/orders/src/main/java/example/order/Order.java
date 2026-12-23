package example.order;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.UUID;

@Entity
@Table(name = "purchase_orders")
class Order {
    @Id private UUID id;
    private boolean cancelled;

    protected Order() {}

    Order(UUID id) {
        this.id = id;
    }

    boolean cancel() {
        if (cancelled) {
            return false;
        }
        cancelled = true;
        return true;
    }
}
