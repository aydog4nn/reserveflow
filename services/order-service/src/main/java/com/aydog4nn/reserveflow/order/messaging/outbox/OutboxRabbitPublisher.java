package com.aydog4nn.reserveflow.order.messaging.outbox;

import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import com.aydog4nn.reserveflow.order.domain.OutboxMessageType;
import com.aydog4nn.reserveflow.order.messaging.config.RabbitMqConfiguration;
import com.aydog4nn.reserveflow.order.messaging.dto.ReserveStockCommand;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class OutboxRabbitPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final Duration confirmTimeout;

    public OutboxRabbitPublisher(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
            @Value("${reserveflow.outbox.confirm-timeout:5s}") Duration confirmTimeout) {
        if (confirmTimeout.toMillis() <= 0) {
            throw new IllegalArgumentException("Broker confirm timeout must be positive");
        }
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.confirmTimeout = confirmTimeout;
    }

    public void publish(OutboxMessage outbox) {
        if (outbox.getMessageType() != OutboxMessageType.RESERVE_STOCK) {
            throw new IllegalArgumentException("Unsupported outbox message type");
        }
        ReserveStockCommand command = objectMapper.readValue(outbox.getPayload(), ReserveStockCommand.class);
        CorrelationData correlation = new CorrelationData();

        rabbitTemplate.convertAndSend(
                RabbitMqConfiguration.COMMANDS_EXCHANGE,
                RabbitMqConfiguration.RESERVE_STOCK_ROUTING_KEY,
                command,
                message -> {
                    message.getMessageProperties().setMessageId(outbox.getId().toString());
                    message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                    return message;
                },
                correlation);

        awaitBrokerConfirmation(correlation);
    }

    private void awaitBrokerConfirmation(CorrelationData correlation) {
        try {
            CorrelationData.Confirm confirm = correlation.getFuture()
                    .get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!confirm.ack()) {
                throw new AmqpException("Broker rejected outbox message: " + confirm.reason());
            }
            if (correlation.getReturned() != null) {
                throw new AmqpException("Outbox message was not routed to a queue");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AmqpException("Interrupted while waiting for broker confirmation", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new AmqpException("Broker confirmation could not be verified", exception);
        }
    }
}
