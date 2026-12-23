package example.order;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface OrdersRepository extends JpaRepository<Order, UUID> {}
