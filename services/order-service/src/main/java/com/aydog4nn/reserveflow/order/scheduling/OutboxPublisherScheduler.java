package com.aydog4nn.reserveflow.order.scheduling;

import com.aydog4nn.reserveflow.order.service.OutboxRelayService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "reserveflow.outbox", name = "enabled", havingValue = "true")
public class OutboxPublisherScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisherScheduler.class);
    private final OutboxRelayService relayService;

    public OutboxPublisherScheduler(OutboxRelayService relayService) {
        this.relayService = relayService;
    }

    @Scheduled(fixedDelayString = "${reserveflow.outbox.fixed-delay-ms:5000}",
            initialDelayString = "${reserveflow.outbox.initial-delay-ms:10000}")
    public void publishPendingMessages() {
        try {
            int publishedCount = relayService.publishPendingBatch();
            if (publishedCount > 0) {
                log.info("Outbox messages published: count={}", publishedCount);
            }
        } catch (RuntimeException exception) {
            log.error("Outbox publishing batch failed", exception);
        }
    }
}
