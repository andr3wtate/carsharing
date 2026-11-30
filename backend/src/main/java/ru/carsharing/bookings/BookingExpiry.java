package ru.carsharing.bookings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

@Component
class BookingExpiry {

    private static final Logger LOG = LoggerFactory.getLogger(BookingExpiry.class);
    private static final int BATCH_SIZE = 100;

    private final BookingRepository repository;
    private final BookingService bookings;

    BookingExpiry(BookingRepository repository, BookingService bookings) {
        this.repository = repository;
        this.bookings = bookings;
    }

    @Scheduled(fixedDelayString = "${carsharing.booking.expiry-interval}",
            initialDelayString = "${carsharing.booking.expiry-interval}")
    void expireBookings() {
        for (long id : repository.expiredCandidates(BATCH_SIZE)) {
            try {
                bookings.expire(id);
            } catch (DataAccessException | TransactionException failure) {
                LOG.error("Could not expire booking {}", id, failure);
            }
        }
    }
}
