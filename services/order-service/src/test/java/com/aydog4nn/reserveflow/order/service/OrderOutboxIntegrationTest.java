package com.aydog4nn.reserveflow.order.service;

import com.aydog4nn.reserveflow.order.client.InventoryClient;
import com.aydog4nn.reserveflow.order.client.dto.InventoryProductResponse;
import com.aydog4nn.reserveflow.order.domain.OutboxMessageType;
import com.aydog4nn.reserveflow.order.domain.PaymentScenario;
import com.aydog4nn.reserveflow.order.dto.request.CreateOrderRequest;
import com.aydog4nn.reserveflow.order.messaging.dto.ReserveStockCommand;
import com.aydog4nn.reserveflow.order.messaging.outbox.StockReservationOutboxFactory;
import com.aydog4nn.reserveflow.order.messaging.producer.InventoryCommandProducer;
import com.aydog4nn.reserveflow.order.repository.OrderRepository;
import com.aydog4nn.reserveflow.order.repository.OutboxMessageRepository;
import com.aydog4nn.reserveflow.order.repository.RequestIdempotencyRepository;
import com.aydog4nn.reserveflow.order.service.abs.IOrderService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.rabbitmq.username=test",
        "spring.rabbitmq.password=test"
})
class OrderOutboxIntegrationTest {

    private static PostgreSQLContainer database;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        String jdbcUrl = System.getProperty("outbox.test.jdbc-url");
        if (jdbcUrl == null) {
            database = new PostgreSQLContainer("postgres:17")
                    .withDatabaseName("reserveflow_outbox_test")
                    .withUsername("test").withPassword("test");
            database.start();
            registry.add("spring.datasource.url", database::getJdbcUrl);
            registry.add("spring.datasource.username", database::getUsername);
            registry.add("spring.datasource.password", database::getPassword);
        } else {
            // Tests truncate their tables; accept only an explicitly named test database.
            if (!jdbcUrl.matches("jdbc:postgresql://[^/]+/reserveflow_outbox_test(?:[?].*)?")) {
                throw new IllegalArgumentException("Use a separate reserveflow_outbox_test database");
            }
            registry.add("spring.datasource.url", () -> jdbcUrl);
            registry.add("spring.datasource.username", () -> System.getProperty("outbox.test.username", "test"));
            registry.add("spring.datasource.password", () -> System.getProperty("outbox.test.password", "test"));
        }
    }

    @AfterAll
    static void stopDatabase() {
        if (database != null) {
            database.stop();
        }
    }

    @Autowired private IOrderService orderService;
    @Autowired private OrderRepository orders;
    @Autowired private RequestIdempotencyRepository idempotency;
    @Autowired private OutboxMessageRepository outbox;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    @MockitoBean private InventoryClient inventoryClient;
    @MockitoBean private InventoryCommandProducer producer;
    @MockitoSpyBean private StockReservationOutboxFactory outboxFactory;

    @BeforeEach
    void prepareDatabaseAndProduct() {
        jdbc.execute("TRUNCATE TABLE request_idempotency, outbox_messages, orders");
        when(inventoryClient.getProduct(any())).thenAnswer(invocation ->
                new InventoryProductResponse(invocation.getArgument(0), new BigDecimal("100.00"), "TRY", true));
    }

    @AfterEach
    void removeFailureConstraint() {
        jdbc.execute("ALTER TABLE outbox_messages DROP CONSTRAINT IF EXISTS test_reject_outbox");
    }

    @Test
    void commitsOrderIdempotencyAndJsonOutboxTogether() {
        var request = request();
        var response = orderService.createOrder(request, "test-client", "first-order");
        var message = outbox.findAll().getFirst();

        assertCounts(1);
        assertEquals(response.orderId(), message.getAggregateId());
        assertEquals(OutboxMessageType.RESERVE_STOCK, message.getMessageType());
        assertNotNull(message.getId());
        assertNotNull(message.getCreatedAt());
        assertNull(message.getPublishedAt());
        assertEquals(new ReserveStockCommand(response.orderId(), request.productId(), request.quantity()),
                objectMapper.readValue(message.getPayload(), ReserveStockCommand.class));
        assertEquals("object", jdbc.queryForObject(
                "SELECT jsonb_typeof(payload) FROM outbox_messages WHERE id = ?", String.class, message.getId()));
    }

    @Test
    void replayKeepsTheSameOrderAndOutboxMessageId() {
        var request = request();
        var first = orderService.createOrder(request, "test-client", "replay");
        UUID messageId = outbox.findAll().getFirst().getId();
        var replay = orderService.createOrder(request, "test-client", "replay");

        assertEquals(first.orderId(), replay.orderId());
        assertEquals(messageId, outbox.findAll().getFirst().getId());
        assertCounts(1);
    }

    @Test
    void databaseRejectingOutboxRollsBackOrderAndIdempotency() {
        jdbc.execute("ALTER TABLE outbox_messages ADD CONSTRAINT test_reject_outbox "
                + "CHECK (message_type <> 'RESERVE_STOCK')");

        assertThrows(DataIntegrityViolationException.class,
                () -> orderService.createOrder(request(), "test-client", "db-failure"));

        assertCounts(0);
        verifyNoInteractions(producer);
    }

    @Test
    void messageCreationFailureRollsBackOrderAndIdempotency() {
        doThrow(new IllegalStateException("Cannot encode stock command")).when(outboxFactory).create(any());

        assertThrows(IllegalStateException.class,
                () -> orderService.createOrder(request(), "test-client", "encoding-failure"));

        assertCounts(0);
        verifyNoInteractions(producer);
    }

    @Test
    void existingDirectPublishFailureLeavesDurableIntentForLaterPublisher() {
        var request = request();
        doThrow(new AmqpException("Broker unavailable")).when(producer).sendReserveStock(any());

        assertThrows(AmqpException.class,
                () -> orderService.createOrder(request, "test-client", "broker-failure"));
        assertCounts(1);
        UUID messageId = outbox.findAll().getFirst().getId();

        doNothing().when(producer).sendReserveStock(any());
        var replay = orderService.createOrder(request, "test-client", "broker-failure");
        assertEquals(replay.orderId(), outbox.findAll().getFirst().getAggregateId());
        assertEquals(messageId, outbox.findAll().getFirst().getId());
        assertCounts(1);
    }

    @Test
    void concurrentSameKeyCreatesOnlyOneOrderAndOneOutboxMessage() throws Exception {
        var request = request();
        var barrier = new CyclicBarrier(2);
        when(inventoryClient.getProduct(any())).thenAnswer(invocation -> {
            barrier.await(10, TimeUnit.SECONDS);
            return new InventoryProductResponse(request.productId(), new BigDecimal("100.00"), "TRY", true);
        });

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> orderService.createOrder(request, "test-client", "concurrent"));
            var second = executor.submit(() -> orderService.createOrder(request, "test-client", "concurrent"));
            assertEquals(first.get(15, TimeUnit.SECONDS).orderId(), second.get(15, TimeUnit.SECONDS).orderId());
        }

        assertCounts(1);
    }

    private CreateOrderRequest request() {
        return new CreateOrderRequest(UUID.randomUUID(), 3, PaymentScenario.SUCCESS);
    }

    private void assertCounts(long expected) {
        assertEquals(expected, orders.count());
        assertEquals(expected, idempotency.count());
        assertEquals(expected, outbox.count());
    }
}
