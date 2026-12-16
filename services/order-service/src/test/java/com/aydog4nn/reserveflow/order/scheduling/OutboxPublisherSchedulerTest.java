package com.aydog4nn.reserveflow.order.scheduling;

import com.aydog4nn.reserveflow.order.service.OutboxRelayService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxPublisherSchedulerTest {

    @Test
    void schedulerIsAbsentByDefault() {
        OutboxRelayService relay = mock(OutboxRelayService.class);
        new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfiguration.class, OutboxPublisherScheduler.class)
                .withBean(OutboxRelayService.class, () -> relay)
                .run(context -> {
                    assertTrue(context.getBeansOfType(OutboxPublisherScheduler.class).isEmpty());
                    verifyNoInteractions(relay);
                });
    }

    @Test
    void enabledSchedulerRetriesAfterAFailedBatch() {
        OutboxRelayService relay = mock(OutboxRelayService.class);
        CountDownLatch calls = new CountDownLatch(2);
        AtomicInteger attempts = new AtomicInteger();
        when(relay.publishPendingBatch()).thenAnswer(invocation -> {
            calls.countDown();
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("Temporary database outage");
            }
            return 1;
        });

        new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfiguration.class, OutboxPublisherScheduler.class)
                .withBean(OutboxRelayService.class, () -> relay)
                .withPropertyValues("reserveflow.outbox.enabled=true",
                        "reserveflow.outbox.fixed-delay-ms=25", "reserveflow.outbox.initial-delay-ms=0")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(calls.await(3, TimeUnit.SECONDS));
                    verify(relay, atLeast(2)).publishPendingBatch();
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingConfiguration {
    }
}
