package com.aydog4nn.reserveflow.order.messaging;

import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import com.aydog4nn.reserveflow.order.domain.OutboxMessageType;
import com.aydog4nn.reserveflow.order.messaging.config.RabbitMqConfiguration;
import com.aydog4nn.reserveflow.order.messaging.dto.ReserveStockCommand;
import com.aydog4nn.reserveflow.order.messaging.outbox.OutboxRabbitPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxRabbitPublisherTest {

    private final RabbitTemplate template = mock(RabbitTemplate.class);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final OutboxRabbitPublisher publisher =
            new OutboxRabbitPublisher(template, mapper, Duration.ofMillis(20));
    private final UUID messageId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID productId = UUID.randomUUID();

    @Test
    void waitsForAckAndUsesTheOutboxIdAndExistingCommandContract() {
        onSend(correlation -> correlation.getFuture().complete(new CorrelationData.Confirm(true, null)));
        publisher.publish(message());

        verify(template).convertAndSend(eq(RabbitMqConfiguration.COMMANDS_EXCHANGE),
                eq(RabbitMqConfiguration.RESERVE_STOCK_ROUTING_KEY),
                eq(new ReserveStockCommand(orderId, productId, 3)),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void rejectsBrokerNack() {
        onSend(correlation -> correlation.getFuture().complete(new CorrelationData.Confirm(false, "test nack")));
        assertThrows(AmqpException.class, () -> publisher.publish(message()));
    }

    @Test
    void rejectsUnroutableMessageEvenWhenBrokerAcksIt() {
        onSend(correlation -> {
            correlation.setReturned(new ReturnedMessage(new Message(new byte[0]), 312, "NO_ROUTE", "exchange", "key"));
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
        });
        assertThrows(AmqpException.class, () -> publisher.publish(message()));
    }

    @Test
    void missingConfirmationTimesOutInsteadOfReportingSuccess() {
        assertThrows(AmqpException.class, () -> publisher.publish(message()));
    }

    @Test
    void exceptionalConfirmationIsNotSuccess() {
        onSend(correlation -> correlation.getFuture().completeExceptionally(new IllegalStateException("connection lost")));
        assertThrows(AmqpException.class, () -> publisher.publish(message()));
    }

    @Test
    void restoresInterruptedFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(AmqpException.class, () -> publisher.publish(message()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void malformedPayloadDoesNotReachRabbit() {
        OutboxMessage invalid = message();
        when(invalid.getPayload()).thenReturn("{invalid-json");
        assertThrows(RuntimeException.class, () -> publisher.publish(invalid));
        verifyNoInteractions(template);
    }

    private OutboxMessage message() {
        OutboxMessage message = mock(OutboxMessage.class);
        when(message.getId()).thenReturn(messageId);
        when(message.getMessageType()).thenReturn(OutboxMessageType.RESERVE_STOCK);
        when(message.getPayload()).thenReturn(mapper.writeValueAsString(new ReserveStockCommand(orderId, productId, 3)));
        return message;
    }

    private void onSend(Consumer<CorrelationData> confirm) {
        doAnswer(invocation -> {
            MessagePostProcessor processor = invocation.getArgument(3);
            Message wire = processor.postProcessMessage(new Message(new byte[0]));
            assertEquals(messageId.toString(), wire.getMessageProperties().getMessageId());
            assertEquals(MessageDeliveryMode.PERSISTENT, wire.getMessageProperties().getDeliveryMode());
            confirm.accept(invocation.getArgument(4));
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }
}
