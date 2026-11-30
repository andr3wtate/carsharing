package ru.carsharing.bookings;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class BookingRepository {

    private final JdbcClient jdbc;

    BookingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Booking> find(long id) {
        return jdbc.sql("SELECT id, user_id, car_id, expires_at, status FROM bookings WHERE id = :id")
                .param("id", id).query(Booking.class).optional();
    }

    List<Booking> activeBookings(long userId, long carId) {
        return jdbc.sql("""
                SELECT id, user_id, car_id, expires_at, status FROM bookings
                WHERE status = 'ACTIVE' AND (user_id = :userId OR car_id = :carId)
                """).param("userId", userId).param("carId", carId).query(Booking.class).list();
    }

    boolean hasActiveTrip(long userId, long carId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM trips t JOIN bookings b ON b.id = t.booking_id
                    WHERE t.finished_at IS NULL AND (b.user_id = :userId OR b.car_id = :carId)
                )
                """).param("userId", userId).param("carId", carId).query(Boolean.class).single();
    }

    Booking insert(long userId, long carId, OffsetDateTime now, OffsetDateTime expiresAt) {
        return jdbc.sql("""
                INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                VALUES (:userId, :carId, :now, :expiresAt, 'ACTIVE')
                RETURNING id, user_id, car_id, expires_at, status
                """).param("userId", userId).param("carId", carId).param("now", now).param("expiresAt", expiresAt)
                .query(Booking.class).single();
    }

    List<Long> expiredCandidates(int limit) {
        return jdbc.sql("""
                SELECT id FROM bookings WHERE status = 'ACTIVE' AND expires_at <= statement_timestamp()
                ORDER BY expires_at, id LIMIT :limit
                """).param("limit", limit).query(Long.class).list();
    }

    void setStatus(long bookingId, Booking.Status status) {
        jdbc.sql("UPDATE bookings SET status = :status WHERE id = :id")
                .param("id", bookingId).param("status", status.name()).update();
    }

    boolean hasBeforePhoto(long bookingId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM photos WHERE booking_id = :id AND kind = 'BEFORE')")
                .param("id", bookingId).query(Boolean.class).single();
    }

    StartedTrip insertTrip(long bookingId, OffsetDateTime now, BigDecimal price) {
        return jdbc.sql("""
                INSERT INTO trips (booking_id, started_at, price_per_minute)
                VALUES (:id, :now, :price) RETURNING id AS trip_id, started_at, price_per_minute
                """).param("id", bookingId).param("now", now).param("price", price).query(StartedTrip.class).single();
    }

    record StartedTrip(long tripId, OffsetDateTime startedAt, BigDecimal pricePerMinute) {
    }
}
