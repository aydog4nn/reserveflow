package com.aydog4nn.reserveflow.order.service;

import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import com.aydog4nn.reserveflow.order.messaging.outbox.OutboxRabbitPublisher;
import com.aydog4nn.reserveflow.order.repository.OutboxMessageRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
public class OutboxRelayService {

    private static final int BATCH_SIZE = 10;

    private final OutboxMessageRepository outboxRepository;
    private final OutboxRabbitPublisher publisher;

    public OutboxRelayService(OutboxMessageRepository outboxRepository, OutboxRabbitPublisher publisher) {
        this.outboxRepository = outboxRepository;
        this.publisher = publisher;
    }

    @Transactional
    public int publishPendingBatch() {
        List<OutboxMessage> messages = outboxRepository.findPendingForUpdate(BATCH_SIZE);
        for (OutboxMessage message : messages) {
            publishAndMark(message);
        }
        return messages.size();
    }

    private void publishAndMark(OutboxMessage message) {
        publisher.publish(message);
        message.markPublished(Instant.now());
    }
}
