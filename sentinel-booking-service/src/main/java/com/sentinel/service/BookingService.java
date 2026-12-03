package com.sentinel.service;

import com.sentinel.dto.TicketSoldEvent;
import com.sentinel.exception.SeatNotFoundException;
import com.sentinel.model.Seat;
import com.sentinel.producer.BookingEventProducer;
import com.sentinel.repository.SeatRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

    private final SeatRepository seatRepository;
    private final RedissonClient redissonClient;
    private final BookingEventProducer eventProducer;
    private final TransactionTemplate transactionTemplate;

    private static final long LOCK_WAIT_TIME = 5;
    private static final long LOCK_LEASE_TIME = 10;

    public ReservationResult reserveSeat(Long seatId) {
        // Fast reject before hitting Redis so already-sold seats don't pile up on the lock.
        // reserveInDb still re-checks inside the lock to stay authoritative under races.
        Seat snapshot = seatRepository.findById(seatId)
                .orElseThrow(() -> new SeatNotFoundException("Seat ID not found: " + seatId));
        if (snapshot.isReserved()) {
            return ReservationResult.ALREADY_RESERVED;
        }

        final String lockKey = "lock:seat:" + seatId;
        final RLock lock = redissonClient.getLock(lockKey);
        ReservationResult result;

        try {
            if (!lock.tryLock(LOCK_WAIT_TIME, LOCK_LEASE_TIME, TimeUnit.SECONDS)) {
                log.warn("Acquisition timeout for SeatID: {}", seatId);
                return ReservationResult.SYSTEM_BUSY;
            }

            try {
                // TransactionTemplate guarantees the commit lands before finally releases the lock.
                Boolean committed = transactionTemplate.execute(status -> reserveInDb(seatId));
                result = Boolean.TRUE.equals(committed)
                        ? ReservationResult.SUCCESS
                        : ReservationResult.ALREADY_RESERVED;
            } finally {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Thread interrupted during reservation for SeatID: {}", seatId);
            return ReservationResult.SYSTEM_BUSY;
        } catch (ObjectOptimisticLockingFailureException e) {
            log.warn("Optimistic locking conflict for SeatID: {}", seatId);
            return ReservationResult.ALREADY_RESERVED;
        }

        // Publish outside the lock so producer init or broker latency doesn't stall waiters.
        // Kept non-fatal for now; the outbox will close this dual-write gap properly.
        if (result == ReservationResult.SUCCESS) {
            try {
                eventProducer.emit(TicketSoldEvent.create(seatId));
            } catch (Exception e) {
                log.error("Kafka emit failed after DB commit for SeatID: {}", seatId, e);
            }
        }

        return result;
    }

    private boolean reserveInDb(Long seatId) {
        return seatRepository.findById(seatId)
                .map(seat -> {
                    if (seat.isReserved()) {
                        return false;
                    }
                    seat.setReserved(true);
                    seatRepository.save(seat);
                    log.info("Reservation persisted for SeatID: {}", seatId);
                    return true;
                })
                .orElseThrow(() -> new SeatNotFoundException("Seat ID not found: " + seatId));
    }
}