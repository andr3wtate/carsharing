package ru.carsharing;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=100ms"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class BookingExpiryIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void automaticallyExpiresDueBookingsAndClosesOnlyTheirCars() {
        long due = booking("DUE", "ACTIVE", -1);
        long live = booking("LIVE", "ACTIVE", 600);
        long completed = booking("COMPLETED", "COMPLETED", -1);
        jdbc.update("INSERT INTO trips (booking_id, started_at, price_per_minute) VALUES (?, CURRENT_TIMESTAMP, 12.00)", completed);

        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                assertThat(state(due)).containsEntry("status", "EXPIRED").containsEntry("is_locked", true));
        assertThat(state(live)).containsEntry("status", "ACTIVE").containsEntry("is_locked", false);
        assertThat(state(completed)).containsEntry("status", "COMPLETED").containsEntry("is_locked", false);
    }

    private long booking(String suffix, String status, int secondsToDeadline) {
        return jdbc.queryForObject("""
                WITH driver AS (
                    INSERT INTO users (name, email, password_hash, created_at)
                    VALUES ('Driver', ?, 'test-hash', CURRENT_TIMESTAMP) RETURNING id
                ), car AS (
                    INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                        price_per_minute, is_serviceable, is_locked)
                    VALUES ('Booking', 'Expiry', ?, 70, 59.934300, 30.335100, 12.00, true, false) RETURNING id
                )
                INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                SELECT driver.id, car.id, CURRENT_TIMESTAMP - interval '10 minutes',
                    CURRENT_TIMESTAMP + ? * interval '1 second', ?
                FROM driver CROSS JOIN car
                RETURNING id
                """, Long.class, suffix + "@example.test", "BOOK-TIMER-" + suffix, secondsToDeadline, status);
    }

    private Map<String, Object> state(long booking) {
        return jdbc.queryForMap("""
                SELECT b.status, c.is_locked FROM bookings b JOIN cars c ON c.id = b.car_id WHERE b.id = ?
                """, booking);
    }
}
