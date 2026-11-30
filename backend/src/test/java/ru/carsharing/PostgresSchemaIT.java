package ru.carsharing;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=1h"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class PostgresSchemaIT {

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    @Test
    void startsAndMigratesFreshPostgres() {
        Health health = RestClient.create("http://127.0.0.1:" + port)
                .get().uri("/actuator/health").retrieve().body(Health.class);
        assertThat(health).isEqualTo(new Health("UP"));

        List<String> tables = jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public'
                """, String.class);
        assertThat(tables).contains("users", "cars", "bookings", "trips", "photos", "flyway_schema_history");

        List<String> migrations = jdbc.queryForList("""
                SELECT version FROM flyway_schema_history WHERE success
                """, String.class);
        assertThat(migrations).contains("1", "2");

        List<String> bookingIndexes = jdbc.queryForList("""
                SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'bookings'
                """, String.class);
        assertThat(bookingIndexes).contains("idx_bookings_user_id", "idx_bookings_car_id",
                "idx_bookings_active_expires_at", "uq_bookings_active_user", "uq_bookings_active_car");
    }

    @Test
    void activeBookingIsUniquePerUserAndCarUntilItIsExpired() {
        long firstUser = createUser("first");
        long secondUser = createUser("second");
        long firstCar = createCar("TEST-1");
        long secondCar = createCar("TEST-2");
        long booking = createBooking(firstUser, firstCar, "ACTIVE");

        assertThatThrownBy(() -> createBooking(firstUser, secondCar, "ACTIVE"))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_bookings_active_user");
        assertThatThrownBy(() -> createBooking(secondUser, firstCar, "ACTIVE"))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_bookings_active_car");

        jdbc.update("UPDATE bookings SET status = 'EXPIRED' WHERE id = ?", booking);
        assertThat(createBooking(firstUser, secondCar, "ACTIVE")).isPositive();
        assertThat(createBooking(secondUser, firstCar, "ACTIVE")).isPositive();
    }

    @Test
    void tripIsUniquePerBookingAndFinalFieldsAreWrittenTogether() {
        long booking = createBooking(createUser("trip"), createCar("TEST-3"), "COMPLETED");
        long trip = createTrip(booking);

        assertThatThrownBy(() -> createTrip(booking))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_trips_booking_id");
        assertThatThrownBy(() -> jdbc.update("UPDATE trips SET finished_at = started_at WHERE id = ?", trip))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_trips_completion");

        int completed = jdbc.update("""
                UPDATE trips SET finished_at = started_at + interval '1 minute', total_cost = 12.00,
                    end_latitude = 59.934300, end_longitude = 30.335100 WHERE id = ?
                """, trip);
        assertThat(completed).isEqualTo(1);
    }

    @Test
    void photoKindRequiresTheCorrespondingForeignKey() {
        long booking = createBooking(createUser("photo"), createCar("TEST-4"), "COMPLETED");
        long trip = createTrip(booking);

        assertThat(insertPhoto("BEFORE", booking, null, "before.jpg")).isEqualTo(1);
        assertThat(insertPhoto("AFTER", null, trip, "after.png")).isEqualTo(1);
        assertThatThrownBy(() -> insertPhoto("BEFORE", null, trip, "wrong-link.jpg"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_photos_kind_link");
        assertThatThrownBy(() -> insertPhoto("AFTER", booking, trip, "both-links.jpg"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_photos_kind_link");
        assertThatThrownBy(() -> insertPhoto("AFTER", null, null, "missing-link.png"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_photos_kind_link");
    }

    private long createUser(String name) {
        return jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, created_at)
                VALUES (?, ?, 'test-hash', CURRENT_TIMESTAMP) RETURNING id
                """, Long.class, name, name + "@example.test");
    }

    private long createCar(String carNumber) {
        return jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES ('Toyota', 'Camry', ?, 75, 59.934300, 30.335100, 12.00, true, true) RETURNING id
                """, Long.class, carNumber);
    }

    private long createBooking(long user, long car, String status) {
        return jdbc.queryForObject("""
                INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                VALUES (?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '10 minutes', ?) RETURNING id
                """, Long.class, user, car, status);
    }

    private long createTrip(long booking) {
        return jdbc.queryForObject("""
                INSERT INTO trips (booking_id, started_at, price_per_minute)
                VALUES (?, CURRENT_TIMESTAMP, 12.00) RETURNING id
                """, Long.class, booking);
    }

    private int insertPhoto(String kind, Long booking, Long trip, String key) {
        return jdbc.update("""
                INSERT INTO photos (kind, booking_id, trip_id, storage_key, uploaded_at)
                VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, kind, booking, trip, key);
    }

    record Health(String status) {
    }
}
