package ru.carsharing;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.carsharing.PostgresLocks.awaitWaiters;
import static ru.carsharing.PostgresLocks.hold;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=1h"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class BookingIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JsonMapper json;

    @LocalServerPort
    private int port;

    @Test
    void createsReadsAndCancelsAnOwnedBooking() throws Exception {
        Session owner = signIn("booking-owner");
        Session other = signIn("booking-other");
        long car = car("BOOK-OWNER", true);
        JsonNode created = response(owner.create(car), 201);
        long id = created.path("bookingId").asLong();
        assertThat(Duration.between(time(created, "serverTime"), time(created, "expiresAt")))
                .isEqualTo(Duration.ofMinutes(10));

        JsonNode repeated = response(owner.create(car), 200);
        assertThat(repeated.path("bookingId").asLong()).isEqualTo(id);
        assertThat(time(repeated, "expiresAt")).isEqualTo(time(created, "expiresAt"));
        assertThat(response(owner.read(id), 200).path("status").asString()).isEqualTo("ACTIVE");
        assertError(other.read(id), 403, "ACCESS_DENIED");
        assertError(other.cancel(id), 403, "ACCESS_DENIED");
        assertThat(availability(owner, car)).isEqualTo("RESERVED");

        unlock(car);
        assertThat(response(owner.cancel(id), 200).path("status").asString()).isEqualTo("CANCELLED");
        assertThat(status(id)).isEqualTo("CANCELLED");
        assertThat(locked(car)).isTrue();
        assertThat(availability(owner, car)).isEqualTo("AVAILABLE");
        response(other.create(car), 201);
        unlock(car);
        assertThat(response(owner.cancel(id), 200).path("status").asString()).isEqualTo("CANCELLED");
        assertThat(locked(car)).isFalse();
    }

    @Test
    void twoUsersCompetingForOneCarCreateOnlyOneBooking() throws Exception {
        Session first = signIn("booking-race-car-a");
        Session second = signIn("booking-race-car-b");
        long car = car("BOOK-RACE-CAR", true);

        try (Connection lock = dataSource.getConnection(); var workers = Executors.newFixedThreadPool(2)) {
            int holder = hold(lock, "SELECT id FROM cars WHERE id = ? FOR UPDATE", car);
            var a = workers.submit(() -> first.create(car));
            var b = workers.submit(() -> second.create(car));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                lock.rollback();
            }
            assertOneCreatedAndOneConflict(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS), "CAR_ALREADY_BOOKED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE car_id = ?", Long.class, car)).isEqualTo(1);
    }

    @Test
    void oneUserCompetingForTwoCarsCreatesOnlyOneBooking() throws Exception {
        Session driver = signIn("booking-race-user");
        long first = car("BOOK-RACE-USER-A", true);
        long second = car("BOOK-RACE-USER-B", true);

        try (Connection lock = dataSource.getConnection(); var workers = Executors.newFixedThreadPool(2)) {
            int holder = hold(lock, "SELECT id FROM users WHERE id = ? FOR UPDATE", driver.userId());
            var a = workers.submit(() -> driver.create(first));
            var b = workers.submit(() -> driver.create(second));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                lock.rollback();
            }
            assertOneCreatedAndOneConflict(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS), "USER_ALREADY_BOOKED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE user_id = ?", Long.class, driver.userId()))
                .isEqualTo(1);
    }

    @Test
    void competingRepeatsReturnTheSameBookingAndDeadline() throws Exception {
        Session driver = signIn("booking-race-repeat");
        long car = car("BOOK-RACE-REPEAT", true);

        try (Connection lock = dataSource.getConnection(); var workers = Executors.newFixedThreadPool(2)) {
            int holder = hold(lock, "SELECT id FROM users WHERE id = ? FOR UPDATE", driver.userId());
            Callable<HttpResponse<String>> create = () -> driver.create(car);
            var a = workers.submit(create);
            var b = workers.submit(create);
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                lock.rollback();
            }
            var first = a.get(10, TimeUnit.SECONDS);
            var second = b.get(10, TimeUnit.SECONDS);
            assertThat(List.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(200, 201);
            JsonNode left = json.readTree(first.body());
            JsonNode right = json.readTree(second.body());
            assertThat(left.path("bookingId")).isEqualTo(right.path("bookingId"));
            assertThat(time(left, "expiresAt")).isEqualTo(time(right, "expiresAt"));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE car_id = ?", Long.class, car)).isEqualTo(1);
    }

    @Test
    void createReleasesExpiredBookingsOfTheDriverAndAnotherOwner() throws Exception {
        Session driver = signIn("booking-stale-driver");
        Session other = signIn("booking-stale-other");
        long oldCar = car("BOOK-STALE-OLD", true);
        long target = car("BOOK-STALE-TARGET", true);
        long own = response(driver.create(oldCar), 201).path("bookingId").asLong();
        long foreign = response(other.create(target), 201).path("bookingId").asLong();
        unlock(oldCar);
        unlock(target);
        moveDeadlineToNow(own);
        moveDeadlineToNow(foreign);

        assertThat(response(other.read(foreign), 200).path("status").asString()).isEqualTo("EXPIRED");
        assertThat(status(foreign)).isEqualTo("ACTIVE");
        assertThat(availability(other, target)).isEqualTo("RESERVED");

        long newId = response(driver.create(target), 201).path("bookingId").asLong();
        assertThat(newId).isNotIn(own, foreign);
        assertThat(status(own)).isEqualTo("EXPIRED");
        assertThat(status(foreign)).isEqualTo("EXPIRED");
        assertThat(locked(oldCar)).isTrue();
        assertThat(locked(target)).isTrue();
        assertThat(status(newId)).isEqualTo("ACTIVE");
        assertThat(response(other.cancel(foreign), 200).path("status").asString()).isEqualTo("EXPIRED");
    }

    @Test
    void concurrentRequestsCanReleaseExpiredBookingsOfEachOther() throws Exception {
        Session first = signIn("booking-expired-race-a");
        Session second = signIn("booking-expired-race-b");
        long firstCar = car("BOOK-EXPIRED-RACE-A", true);
        long secondCar = car("BOOK-EXPIRED-RACE-B", true);
        long oldFirst = response(first.create(firstCar), 201).path("bookingId").asLong();
        long oldSecond = response(second.create(secondCar), 201).path("bookingId").asLong();
        moveDeadlineToNow(oldFirst);
        moveDeadlineToNow(oldSecond);

        try (Connection lock = dataSource.getConnection(); var workers = Executors.newFixedThreadPool(2)) {
            int holder = hold(lock, "SELECT id FROM cars WHERE id IN (?, ?) ORDER BY id FOR UPDATE", firstCar, secondCar);
            var a = workers.submit(() -> first.create(secondCar));
            var b = workers.submit(() -> second.create(firstCar));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                lock.rollback();
            }
            assertThat(response(a.get(10, TimeUnit.SECONDS), 201).path("bookingId").asLong()).isNotIn(oldFirst, oldSecond);
            assertThat(response(b.get(10, TimeUnit.SECONDS), 201).path("bookingId").asLong()).isNotIn(oldFirst, oldSecond);
        }
        assertThat(status(oldFirst)).isEqualTo("EXPIRED");
        assertThat(status(oldSecond)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForList("SELECT car_id FROM bookings WHERE status = 'ACTIVE' AND user_id IN (?, ?)",
                Long.class, first.userId(), second.userId())).containsExactlyInAnyOrder(firstCar, secondCar);
    }

    @Test
    void cancelChecksDeadlineAfterWaitingForPostgresRowLock() throws Exception {
        Session owner = signIn("booking-deadline");
        long car = car("BOOK-DEADLINE", true);
        long id = response(owner.create(car), 201).path("bookingId").asLong();
        unlock(car);
        try (Connection lock = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(lock, "SELECT id FROM cars WHERE id = ? FOR UPDATE", car);
            var result = worker.submit(() -> owner.cancel(id));
            try {
                awaitWaiters(jdbc, holder, 1);
                moveDeadlineToNow(id);
            } finally {
                lock.rollback();
            }
            assertThat(response(result.get(10, TimeUnit.SECONDS), 200).path("status").asString()).isEqualTo("EXPIRED");
        }
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(locked(car)).isTrue();
    }

    @Test
    void refusesActiveTripsUnavailableCarsAndInvalidRequests() throws Exception {
        Session owner = signIn("booking-in-trip");
        Session other = signIn("booking-outside-trip");
        long rented = car("BOOK-RENTED", true);
        long available = car("BOOK-OTHER", true);
        long unavailable = car("BOOK-UNSERVICEABLE", false);
        long completed = response(owner.create(rented), 201).path("bookingId").asLong();
        jdbc.update("UPDATE bookings SET status = 'COMPLETED' WHERE id = ?", completed);
        jdbc.update("INSERT INTO trips (booking_id, started_at, price_per_minute) VALUES (?, CURRENT_TIMESTAMP, 12.00)", completed);

        assertError(owner.create(available), 409, "ACTIVE_TRIP");
        assertError(other.create(rented), 409, "ACTIVE_TRIP");
        assertError(owner.cancel(completed), 409, "BOOKING_COMPLETED");
        assertError(other.create(unavailable), 409, "CAR_UNAVAILABLE");
        assertError(other.create(0), 400, "INVALID_REQUEST");
        assertError(other.client().post("/api/bookings", "{\"carId\":1.5}", other.csrf()), 400, "INVALID_REQUEST");
        assertError(other.create(Long.MAX_VALUE), 404, "CAR_NOT_FOUND");
        assertError(other.read(Long.MAX_VALUE), 404, "BOOKING_NOT_FOUND");
        assertError(other.client().post("/api/bookings/" + completed + "/cancel", null, null), 403, "INVALID_CSRF_TOKEN");
        assertError(new ApiTestClient(port).get("/api/bookings/" + completed), 401, "AUTH_REQUIRED");
    }

    private Session signIn(String name) throws IOException, InterruptedException {
        var client = new ApiTestClient(port);
        JsonNode csrf = response(client.get("/api/auth/csrf"), 200);
        String identity = "\"email\":\"" + name + "@example.test\",\"password\":\"test-booking-password\"";
        long id = response(client.post("/api/auth/register", "{\"name\":\"Driver\"," + identity + "}", csrf), 201)
                .path("id").asLong();
        assertThat(client.post("/api/auth/login", "{" + identity + "}", csrf).statusCode()).isEqualTo(200);
        return new Session(client, response(client.get("/api/auth/csrf"), 200), id);
    }

    private JsonNode response(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("response: %s", response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response(response, status).path("code").asString()).isEqualTo(code);
    }

    private void assertOneCreatedAndOneConflict(HttpResponse<String> first, HttpResponse<String> second, String code) {
        assertThat(List.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(201, 409);
        assertError(first.statusCode() == 409 ? first : second, 409, code);
    }

    private static OffsetDateTime time(JsonNode node, String key) {
        return OffsetDateTime.parse(node.path(key).asString());
    }

    private long car(String number, boolean serviceable) {
        return jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES ('Booking', 'Test', ?, 70, 59.934300, 30.335100, 12.00, ?, true) RETURNING id
                """, Long.class, number, serviceable);
    }

    private String availability(Session session, long car) throws IOException, InterruptedException {
        return response(session.client().get("/api/cars/" + car), 200).path("availability").asString();
    }

    private String status(long booking) {
        return jdbc.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, booking);
    }

    private boolean locked(long car) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_locked FROM cars WHERE id = ?", Boolean.class, car));
    }

    private void unlock(long car) {
        jdbc.update("UPDATE cars SET is_locked = false WHERE id = ?", car);
    }

    private void moveDeadlineToNow(long booking) {
        jdbc.update("UPDATE bookings SET expires_at = clock_timestamp() WHERE id = ?", booking);
    }

    private record Session(ApiTestClient client, JsonNode csrf, long userId) {

        HttpResponse<String> create(long car) throws IOException, InterruptedException {
            return client.post("/api/bookings", "{\"carId\":" + car + "}", csrf);
        }

        HttpResponse<String> read(long id) throws IOException, InterruptedException {
            return client.get("/api/bookings/" + id);
        }

        HttpResponse<String> cancel(long id) throws IOException, InterruptedException {
            return client.post("/api/bookings/" + id + "/cancel", null, csrf);
        }
    }
}
