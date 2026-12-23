package example.order;

import java.util.Optional;
import java.util.UUID;

interface InvoiceLookup {
    Optional<UUID> findInvoiceByNumber(String number);
}
