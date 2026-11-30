package ru.carsharing.rental;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class CurrentRentalRepository {

    private final JdbcClient jdbc;

    CurrentRentalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Snapshot> find(String email) {
        return jdbc.sql("""
                SELECT active_trip.id AS trip_id, active_trip.car_id AS trip_car_id,
                       booking.id AS booking_id, booking.car_id AS booking_car_id,
                       booking.expires_at, statement_timestamp() AS server_time
                FROM users u
                LEFT JOIN LATERAL (
                    SELECT t.id, b.car_id FROM bookings b JOIN trips t ON t.booking_id = b.id
                    WHERE b.user_id = u.id AND t.finished_at IS NULL
                    ORDER BY t.id DESC LIMIT 1
                ) active_trip ON true
                LEFT JOIN bookings booking ON booking.user_id = u.id AND booking.status = 'ACTIVE'
                    AND booking.expires_at > statement_timestamp()
                WHERE u.email = :email
                """).param("email", email).query(Snapshot.class).optional();
    }

    record Snapshot(Long tripId, Long tripCarId, Long bookingId, Long bookingCarId,
                    OffsetDateTime expiresAt, OffsetDateTime serverTime) {
    }
}
