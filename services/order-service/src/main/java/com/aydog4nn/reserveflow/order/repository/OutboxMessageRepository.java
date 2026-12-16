package com.aydog4nn.reserveflow.order.repository;

import com.aydog4nn.reserveflow.order.domain.OutboxMessage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface OutboxMessageRepository extends JpaRepository<OutboxMessage, UUID> {
}
