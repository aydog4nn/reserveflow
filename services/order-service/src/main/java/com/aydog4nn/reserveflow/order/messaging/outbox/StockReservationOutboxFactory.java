package com.aydog4nn.reserveflow.order.messaging.outbox;

import com.aydog4nn.reserveflow.order.domain.Order;
import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import com.aydog4nn.reserveflow.order.domain.OutboxMessageType;
import com.aydog4nn.reserveflow.order.messaging.dto.ReserveStockCommand;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class StockReservationOutboxFactory {

    private final ObjectMapper objectMapper;

    public StockReservationOutboxFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public OutboxMessage create(Order order) {
        ReserveStockCommand command = new ReserveStockCommand(
                order.getId(), order.getProductId(), order.getQuantity());

        return new OutboxMessage(order.getId(), OutboxMessageType.RESERVE_STOCK,
                objectMapper.writeValueAsString(command));
    }
}
