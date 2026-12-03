package com.sentinel.producer;

import com.sentinel.model.OutboxEvent;
import com.sentinel.repository.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxPublisher {

    private final OutboxEventRepository outboxRepository;
    private final BookingEventProducer eventProducer;

    @Scheduled(fixedDelay = 1000)
    public void publishPendingEvents() {
        List<OutboxEvent> pending = outboxRepository.findTop50ByStatusOrderByCreatedAtAsc(OutboxEvent.OutboxStatus.PENDING);
        if (pending.isEmpty()) {
            return;
        }

        // Kept outside a wrapping @Transactional so slow broker calls don't hold a DB connection open.
        for (OutboxEvent event : pending) {
            try {
                eventProducer.publishSync(event.getTopic(), event.getAggregateId(), event.getPayload());
                event.setStatus(OutboxEvent.OutboxStatus.PUBLISHED);
                event.setPublishedAt(Instant.now());
                event.setLastError(null);
                outboxRepository.save(event);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Outbox relay interrupted while publishing event {}", event.getId());
                break;
            } catch (Exception e) {
                event.setAttempts(event.getAttempts() + 1);
                event.setLastError(e.getMessage());
                outboxRepository.save(event);
                log.error("Outbox publish failed for SeatID: {} (attempt {}). Will retry on next poll.",
                        event.getAggregateId(), event.getAttempts(), e);
                // Stop this batch if the broker is down rather than timing out on every remaining row.
                break;
            }
        }
    }
}