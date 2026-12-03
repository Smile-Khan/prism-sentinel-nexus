package com.sentinel.service;

import com.sentinel.dto.TicketSoldEvent;
import com.sentinel.exception.SeatNotFoundException;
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

    public ReservationResult reserveSeat(Long seatId) {
        final String lockKey = "lock:seat:" + seatId;
        final RLock lock = redissonClient.getLock(lockKey);

        try {
            boolean isLocked = lock.tryLock(LOCK_WAIT_TIME, LOCK_LEASE_TIME, TimeUnit.SECONDS);

            if (!isLocked) {
                log.warn("Acquisition timeout for SeatID: {}", seatId);
                return ReservationResult.SYSTEM_BUSY;
            }

            try {
                // Transaction commits inside execute() BEFORE finally unlocks
                Boolean success = transactionTemplate.execute(status -> reserveInDb(seatId));

                if (Boolean.TRUE.equals(success)) {
                    try {
                        eventProducer.emit(TicketSoldEvent.create(seatId));
                    } catch (Exception e) {
                        // Seat is already committed in DB; log and return SUCCESS so client isn't misled by a 500
                        log.error("Kafka emit failed after DB commit for SeatID: {}", seatId, e);
                    }
                    return ReservationResult.SUCCESS;
                } else {
                    return ReservationResult.ALREADY_RESERVED;
                }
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
    }
    private final SeatRepository seatRepository;
    private final RedissonClient redissonClient;
    private final BookingEventProducer eventProducer;

    private final TransactionTemplate transactionTemplate;
    private static final long LOCK_WAIT_TIME = 5;

    private static final long LOCK_LEASE_TIME = 10;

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