package com.aydog4nn.reserveflow.order.service;

import com.aydog4nn.reserveflow.order.client.InventoryClient;
import com.aydog4nn.reserveflow.order.client.dto.InventoryProductResponse;
import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import com.aydog4nn.reserveflow.order.domain.PaymentScenario;
import com.aydog4nn.reserveflow.order.dto.request.CreateOrderRequest;
import com.aydog4nn.reserveflow.order.messaging.config.RabbitMqConfiguration;
import com.aydog4nn.reserveflow.order.messaging.dto.ReserveStockCommand;
import com.aydog4nn.reserveflow.order.repository.OutboxMessageRepository;
import com.aydog4nn.reserveflow.order.service.abs.IOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "reserveflow.outbox.enabled=false"
})
@Testcontainers
class OutboxRelayIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
            .withDatabaseName("outbox_relay_test").withUsername("test").withPassword("test")
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(command -> command.getHostConfig().withMemory(256L * 1024 * 1024));

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4.2.9-management")
            .withEnv("RABBITMQ_DEFAULT_USER", "test")
            .withEnv("RABBITMQ_DEFAULT_PASS", "test")
            .withEnv("RABBITMQ_DEFAULT_VHOST", "reserveflow")
            .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "+S 1:1 +A 2")
            .withExposedPorts(5672)
            .waitingFor(Wait.forListeningPort())
            .withCreateContainerCmdModifier(command -> command.getHostConfig().withMemory(384L * 1024 * 1024));

    @DynamicPropertySource
    static void connectionProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> "test");
        registry.add("spring.rabbitmq.password", () -> "test");
    }

    @Autowired private IOrderService orderService;
    @Autowired private OutboxRelayService relay;
    @Autowired private OutboxMessageRepository outbox;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private AmqpAdmin admin;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private InventoryClient inventoryClient;

    @BeforeEach
    void resetIsolatedFixtures() {
        jdbc.execute("TRUNCATE TABLE request_idempotency, outbox_messages, orders");
        admin.declareQueue(new org.springframework.amqp.core.Queue(RabbitMqConfiguration.RESERVE_STOCK_QUEUE, true));
        admin.declareExchange(new org.springframework.amqp.core.TopicExchange(RabbitMqConfiguration.COMMANDS_EXCHANGE, true, false));
        admin.declareBinding(stockBinding());
        admin.purgeQueue(RabbitMqConfiguration.RESERVE_STOCK_QUEUE, false);
        when(inventoryClient.getProduct(any())).thenAnswer(invocation ->
                new InventoryProductResponse(invocation.getArgument(0), new BigDecimal("100.00"), "TRY", true));
    }

    @AfterEach
    void restoreRoutingAndConstraints() {
        jdbc.execute("ALTER TABLE outbox_messages DROP CONSTRAINT IF EXISTS test_reject_published");
        admin.declareBinding(stockBinding());
    }

    @Test
    void publishesOnlyViaRelayAndMarksAfterRealBrokerAck() {
        OutboxMessage message = createOrder();
        assertNull(rabbit.receive(RabbitMqConfiguration.RESERVE_STOCK_QUEUE));
        assertNull(message.getPublishedAt());

        assertEquals(1, relay.publishPendingBatch());

        Message wire = receive();
        assertEquals(message.getId().toString(), wire.getMessageProperties().getMessageId());
        assertEquals(MessageDeliveryMode.PERSISTENT, wire.getMessageProperties().getReceivedDeliveryMode());
        ReserveStockCommand command = mapper.readValue(new String(wire.getBody(), StandardCharsets.UTF_8), ReserveStockCommand.class);
        assertEquals(message.getAggregateId(), command.orderId());
        assertNotNull(outbox.findById(message.getId()).orElseThrow().getPublishedAt());
        assertEquals(0, relay.publishPendingBatch());
        assertNull(rabbit.receive(RabbitMqConfiguration.RESERVE_STOCK_QUEUE));
    }

    @Test
    void returnedMessageRemainsPendingAndSucceedsWhenRoutingIsRestored() {
        OutboxMessage message = createOrder();
        admin.removeBinding(stockBinding());

        assertThrows(AmqpException.class, relay::publishPendingBatch);
        assertNull(outbox.findById(message.getId()).orElseThrow().getPublishedAt());
        assertNull(rabbit.receive(RabbitMqConfiguration.RESERVE_STOCK_QUEUE));

        admin.declareBinding(stockBinding());
        assertEquals(1, relay.publishPendingBatch());
        assertEquals(message.getId().toString(), receive().getMessageProperties().getMessageId());
    }

    @Test
    void failedDatabaseCommitAfterAckCausesRedeliveryWithTheSameMessageId() {
        OutboxMessage message = createOrder();
        jdbc.execute("ALTER TABLE outbox_messages ADD CONSTRAINT test_reject_published CHECK (published_at IS NULL)");

        assertThrows(DataIntegrityViolationException.class, relay::publishPendingBatch);
        assertNull(outbox.findById(message.getId()).orElseThrow().getPublishedAt());
        assertEquals(message.getId().toString(), receive().getMessageProperties().getMessageId());

        jdbc.execute("ALTER TABLE outbox_messages DROP CONSTRAINT test_reject_published");
        assertEquals(1, relay.publishPendingBatch());
        assertEquals(message.getId().toString(), receive().getMessageProperties().getMessageId());
        assertNotNull(outbox.findById(message.getId()).orElseThrow().getPublishedAt());
    }

    @Test
    void skipsARowLockedByAnotherWorkerAndProcessesItAfterRelease() throws Exception {
        OutboxMessage lockedMessage = createOrder();
        OutboxMessage otherMessage = createOrder();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM outbox_messages WHERE id = ? FOR UPDATE", UUID.class, lockedMessage.getId());
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release test lock");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                assertEquals(1, relay.publishPendingBatch());
                assertEquals(otherMessage.getId().toString(), receive().getMessageProperties().getMessageId());
                assertNull(outbox.findById(lockedMessage.getId()).orElseThrow().getPublishedAt());
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
        }

        assertEquals(1, relay.publishPendingBatch());
        assertEquals(lockedMessage.getId().toString(), receive().getMessageProperties().getMessageId());
    }

    @Test
    void processesAtMostTenRecordsPerBatch() {
        for (int i = 0; i < 11; i++) {
            createOrder();
        }
        assertEquals(10, relay.publishPendingBatch());
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM outbox_messages WHERE published_at IS NULL", Long.class));
        assertEquals(1, relay.publishPendingBatch());
        assertEquals(0, relay.publishPendingBatch());
        for (int i = 0; i < 11; i++) {
            receive();
        }
        assertNull(rabbit.receive(RabbitMqConfiguration.RESERVE_STOCK_QUEUE));
    }

    private OutboxMessage createOrder() {
        var response = orderService.createOrder(
                new CreateOrderRequest(UUID.randomUUID(), 3, PaymentScenario.SUCCESS),
                "relay-test", UUID.randomUUID().toString());
        return outbox.findAll().stream().filter(message -> message.getAggregateId().equals(response.orderId()))
                .findFirst().orElseThrow();
    }

    private Message receive() {
        Message message = rabbit.receive(RabbitMqConfiguration.RESERVE_STOCK_QUEUE, 3000);
        assertNotNull(message);
        return message;
    }

    private Binding stockBinding() {
        return new Binding(RabbitMqConfiguration.RESERVE_STOCK_QUEUE, Binding.DestinationType.QUEUE,
                RabbitMqConfiguration.COMMANDS_EXCHANGE, RabbitMqConfiguration.RESERVE_STOCK_ROUTING_KEY, null);
    }
}
