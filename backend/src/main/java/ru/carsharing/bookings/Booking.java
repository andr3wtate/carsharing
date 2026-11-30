package ru.carsharing.bookings;

import java.time.OffsetDateTime;

record Booking(long id, long userId, long carId, OffsetDateTime expiresAt, Status status) {

    boolean isDueAt(OffsetDateTime time) {
        return status == Status.ACTIVE && !expiresAt.isAfter(time);
    }

    enum Status {
        ACTIVE, CANCELLED, EXPIRED, COMPLETED
    }
}
