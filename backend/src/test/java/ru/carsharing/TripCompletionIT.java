package ru.carsharing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.carsharing.ApiTestClient.Photo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.carsharing.PostgresLocks.awaitWaiters;
import static ru.carsharing.PostgresLocks.hold;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=1h"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class TripCompletionIT {

    private static final String HOLD_CAR = "SELECT id FROM cars WHERE id = ? FOR UPDATE";
    private static final OffsetDateTime HISTORY_DATE = OffsetDateTime.parse("2026-06-01T12:00:00Z");

    @TempDir
    static Path storageRoot;

    @DynamicPropertySource
    static void photoDirectory(DynamicPropertyRegistry registry) {
        registry.add("carsharing.photos.directory", () -> storageRoot.toString());
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JsonMapper json;

    @Autowired
    private DataSource dataSource;

    @LocalServerPort
    private int port;

    @Test
    void requiresAfterAndTheZoneAndReturnsTheStoredResultAfterRebooking() throws Exception {
        Fixture trip = start("complete-guards");
        Photo png = image("png");
        Photo incompletePng = new Photo("incomplete.png", Arrays.copyOf(png.bytes(), png.bytes().length - 12));
        var invalidUpload = trip.owner().client().photos(trip.path() + "/photos", trip.owner().csrf(), incompletePng);
        assertError(invalidUpload, 415, "INVALID_PHOTO");
        assertThat(countAfter(trip)).isZero();
        assertError(complete(trip.owner(), trip), 409, "AFTER_PHOTO_REQUIRED");
        assertRemainsActiveAndOpen(trip);

        long after = after(trip, png);
        location(trip, "59.849999", "30.55");
        assertError(complete(trip.owner(), trip), 409, "OUTSIDE_COMPLETION_ZONE");
        assertRemainsActiveAndOpen(trip);
        assertThat(countAfter(trip)).isEqualTo(1);

        location(trip, "59.85", "30.55");
        jdbc.update("UPDATE trips SET started_at = clock_timestamp() - interval '620 seconds' WHERE id = ?", trip.id());
        jdbc.update("UPDATE cars SET price_per_minute = 99.99 WHERE id = ?", trip.carId());
        JsonNode completed = response(complete(trip.owner(), trip), 200);
        assertThat(completed.path("tripId").asLong()).isEqualTo(trip.id());
        assertThat(completed.path("totalCost").decimalValue()).isEqualByComparingTo("132.00");
        assertThat(isLocked(trip)).isTrue();
        assertThat(response(trip.owner().client().get("/api/cars/" + trip.carId()), 200)
                .path("availability").asString()).isEqualTo("AVAILABLE");

        var laterDriver = signIn("complete-later-driver");
        long laterBooking = book(laterDriver, trip.carId());
        open(laterDriver, laterBooking);
        jdbc.update("UPDATE cars SET latitude = 60.01, longitude = 30.25 WHERE id = ?", trip.carId());
        assertThat(response(complete(trip.owner(), trip), 200)).isEqualTo(completed);
        assertThat(isLocked(trip)).isFalse();
        var details = response(trip.owner().client().get(trip.path()), 200);
        assertThat(details.path("finishedAt")).isEqualTo(completed.path("finishedAt"));
        assertThat(details.path("pricePerMinute").decimalValue()).isEqualByComparingTo("12.00");
        assertThat(details.path("totalCost").decimalValue()).isEqualByComparingTo("132.00");
        assertThat(details.path("durationSeconds").decimalValue()).isGreaterThanOrEqualTo(BigDecimal.valueOf(620));
        assertThat(details.path("endLatitude").decimalValue()).isEqualByComparingTo("59.85");
        assertThat(details.path("endLongitude").decimalValue()).isEqualByComparingTo("30.55");
        assertThat(content(trip.owner(), after).statusCode()).isEqualTo(200);
    }

    @Test
    void completesAndPersistsACostBeyondTheOldColumnLimit() throws Exception {
        Session driver = signIn("complete-large-total");
        long car = createCar("complete-large-total");
        jdbc.update("UPDATE cars SET price_per_minute = 99999999.99 WHERE id = ?", car);
        Fixture trip = start(driver, car);
        after(trip, image("png"));
        jdbc.update("UPDATE trips SET started_at = clock_timestamp() - interval '6001 seconds' WHERE id = ?", trip.id());

        var completed = response(complete(driver, trip), 200);
        assertThat(completed.path("totalCost").decimalValue()).isEqualByComparingTo("10099999998.99");
        assertThat(jdbc.queryForObject("SELECT total_cost FROM trips WHERE id = ?", BigDecimal.class, trip.id()))
                .isEqualByComparingTo("10099999998.99");
        assertThat(isLocked(trip)).isTrue();
        assertThat(response(complete(driver, trip), 200)).isEqualTo(completed);
        assertThat(response(driver.client().get("/api/trips"), 200).get(0).path("totalCost").decimalValue())
                .isEqualByComparingTo("10099999998.99");
    }

    @Test
    void rollsBackClosingOrFinishingFailuresAndRetainsAfterPhotos() throws Exception {
        Fixture trip = start("complete-rollback");
        long after = after(trip, image("png"));
        jdbc.execute("ALTER TABLE cars ADD CONSTRAINT it_deny_car_lock CHECK (id <> " + trip.carId() + " OR NOT is_locked) NOT VALID");
        try {
            assertError(complete(trip.owner(), trip), 503, "CAR_LOCK_FAILED");
            assertRemainsActiveAndOpen(trip);
        } finally {
            jdbc.execute("ALTER TABLE cars DROP CONSTRAINT it_deny_car_lock");
        }

        jdbc.execute("ALTER TABLE trips ADD CONSTRAINT it_deny_finish CHECK (id <> " + trip.id() + " OR finished_at IS NULL) NOT VALID");
        try {
            assertThat(complete(trip.owner(), trip).statusCode()).isEqualTo(500);
            assertRemainsActiveAndOpen(trip);
        } finally {
            jdbc.execute("ALTER TABLE trips DROP CONSTRAINT it_deny_finish");
        }
        assertThat(countAfter(trip)).isEqualTo(1);
        assertThat(content(trip.owner(), after).statusCode()).isEqualTo(200);
        response(complete(trip.owner(), trip), 200);
    }

    @Test
    void completesAnAlreadyLockedCarWithoutWritingItsLockAgain() throws Exception {
        Fixture trip = start("complete-locked");
        after(trip, image("png"));
        response(trip.owner().client().put(trip.path() + "/lock", "{\"locked\":true}", trip.owner().csrf()), 200);
        jdbc.execute("ALTER TABLE cars ADD CONSTRAINT it_deny_locked_car_update CHECK (id <> " + trip.carId() + ") NOT VALID");
        try {
            response(complete(trip.owner(), trip), 200);
            assertThat(isLocked(trip)).isTrue();
        } finally {
            jdbc.execute("ALTER TABLE cars DROP CONSTRAINT it_deny_locked_car_update");
        }
    }

    @Test
    void concurrentCompletionsReturnExactlyTheSamePersistedReceipt() throws Exception {
        Fixture trip = start("complete-parallel");
        after(trip, image("png"));
        try (var blocker = dataSource.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            int holder = hold(blocker, HOLD_CAR, trip.carId());
            var first = pool.submit(() -> complete(trip.owner(), trip));
            var second = pool.submit(() -> complete(trip.owner(), trip));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                blocker.rollback();
            }
            JsonNode a = response(first.get(10, TimeUnit.SECONDS), 200);
            JsonNode b = response(second.get(10, TimeUnit.SECONDS), 200);
            assertThat(a).isEqualTo(b);
            assertThat(jdbc.queryForObject("SELECT finished_at FROM trips WHERE id = ?", OffsetDateTime.class, trip.id()))
                    .isEqualTo(OffsetDateTime.parse(a.path("finishedAt").asString()));
        }
        assertThat(isLocked(trip)).isTrue();
    }

    @Test
    void completionRechecksCoordinatesAfterWaitingForTheCar() throws Exception {
        Fixture trip = start("complete-after-location");
        after(trip, image("png"));
        try (var blocker = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(blocker, "SELECT id FROM users WHERE id = ? FOR UPDATE", trip.owner().id());
            hold(blocker, HOLD_CAR, trip.carId());
            var result = worker.submit(() -> complete(trip.owner(), trip));
            try {
                awaitWaiters(jdbc, holder, 1);
                try (var update = blocker.prepareStatement("UPDATE cars SET latitude = 60.050001 WHERE id = ?")) {
                    update.setLong(1, trip.carId());
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                blocker.commit();
            } finally {
                blocker.rollback();
            }
            assertError(result.get(10, TimeUnit.SECONDS), 409, "OUTSIDE_COMPLETION_ZONE");
        }
        assertRemainsActiveAndOpen(trip);
    }

    @Test
    void returnsOnlyTheOwnersCompletedHistoryInStableOrderAndPages() throws Exception {
        Session owner = signIn("history-owner");
        Session stranger = signIn("history-stranger");
        Session empty = signIn("history-empty");
        long older = seedCompleted(owner, createCar("history-old"), HISTORY_DATE);
        long newer = seedCompleted(owner, createCar("history-new"), HISTORY_DATE.plusHours(1));
        long sameTime = seedCompleted(owner, createCar("history-tie"), HISTORY_DATE.plusHours(1));
        long foreign = seedCompleted(stranger, createCar("history-foreign"), HISTORY_DATE.plusHours(2));
        start(owner, createCar("history-active"));

        assertThat(history(owner, "?status=COMPLETED")).containsExactly(sameTime, newer, older);
        assertThat(history(owner, "?page=0&size=2")).containsExactly(sameTime, newer);
        assertThat(history(owner, "?page=1&size=2")).containsExactly(older);
        assertThat(history(stranger, "")).containsExactly(foreign);
        assertThat(history(empty, "")).isEmpty();
        assertError(owner.client().get("/api/trips?status=ACTIVE"), 400, "INVALID_REQUEST");
        assertError(owner.client().get("/api/trips?page=-1"), 400, "INVALID_REQUEST");
        assertError(owner.client().get("/api/trips?size=101"), 400, "INVALID_REQUEST");
        assertError(stranger.client().get("/api/trips/" + newer), 403, "ACCESS_DENIED");
        assertError(new ApiTestClient(port).get("/api/trips"), 401, "AUTH_REQUIRED");
    }

    @Test
    void servesBeforeAndAfterOnlyToTheOwnerWithoutExposingStoragePaths() throws Exception {
        Fixture trip = start("private-photo-owner");
        Session stranger = signIn("private-photo-stranger");
        Photo jpeg = image("jpeg");
        long after = after(trip, jpeg);
        assertError(complete(stranger, trip), 403, "ACCESS_DENIED");
        response(complete(trip.owner(), trip), 200);

        var photos = response(trip.owner().client().get(trip.path() + "/photos"), 200);
        assertThat(photos.size()).isEqualTo(2);
        assertThat(photos.get(0).path("kind").asString()).isEqualTo("BEFORE");
        assertThat(photos.get(0).path("photoId").asLong()).isEqualTo(trip.beforeId());
        assertThat(photos.get(1).path("kind").asString()).isEqualTo("AFTER");
        assertThat(photos.get(1).path("photoId").asLong()).isEqualTo(after);
        assertThat(photos.get(1).size()).isEqualTo(3);
        assertThat(photos.get(1).path("uploadedAt").asString()).isNotBlank();
        assertError(stranger.client().get(trip.path() + "/photos"), 403, "ACCESS_DENIED");
        assertError(stranger.client().get(contentPath(trip.beforeId())), 403, "ACCESS_DENIED");
        assertError(stranger.client().get(contentPath(after)), 403, "ACCESS_DENIED");
        assertError(new ApiTestClient(port).get(contentPath(after)), 401, "AUTH_REQUIRED");

        var before = content(trip.owner(), trip.beforeId());
        assertThat(before.statusCode()).isEqualTo(200);
        assertThat(before.headers().firstValue("Content-Type")).hasValue("image/png");
        assertThat(before.body()).isEqualTo(image("png").bytes());
        var downloaded = content(trip.owner(), after);
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.headers().firstValue("Content-Type")).hasValue("image/jpeg");
        assertThat(downloaded.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(downloaded.body()).isEqualTo(jpeg.bytes());

        String key = jdbc.queryForObject("SELECT storage_key FROM photos WHERE id = ?", String.class, after);
        Files.delete(storageRoot.resolve(key));
        assertError(stranger.client().get(contentPath(after)), 403, "ACCESS_DENIED");
        assertError(trip.owner().client().get(contentPath(after)), 404, "PHOTO_CONTENT_NOT_FOUND");
        assertError(trip.owner().client().get(contentPath(Long.MAX_VALUE)), 404, "PHOTO_NOT_FOUND");
    }

    private Fixture start(String name) throws Exception {
        return start(signIn(name), createCar(name));
    }

    private Fixture start(Session session, long car) throws Exception {
        long booking = book(session, car);
        open(session, booking);
        long before = response(session.client().photos("/api/bookings/" + booking + "/photos", session.csrf(), image("png")), 201)
                .get(0).path("photoId").asLong();
        long trip = response(session.client().post("/api/trips", "{\"bookingId\":" + booking + "}", session.csrf()), 201)
                .path("tripId").asLong();
        return new Fixture(session, car, trip, before);
    }

    private long book(Session session, long car) throws Exception {
        return response(session.client().post("/api/bookings", "{\"carId\":" + car + "}", session.csrf()), 201)
                .path("bookingId").asLong();
    }

    private void open(Session session, long booking) throws Exception {
        response(session.client().put("/api/bookings/" + booking + "/lock", "{\"locked\":false}", session.csrf()), 200);
    }

    private long after(Fixture trip, Photo photo) throws Exception {
        return response(trip.owner().client().photos(trip.path() + "/photos", trip.owner().csrf(), photo), 201)
                .get(0).path("photoId").asLong();
    }

    private void location(Fixture trip, String latitude, String longitude) throws Exception {
        String payload = "{\"latitude\":" + latitude + ",\"longitude\":" + longitude + "}";
        response(trip.owner().client().put(trip.path() + "/location", payload, trip.owner().csrf()), 200);
    }

    private static HttpResponse<String> complete(Session driver, Fixture trip) throws IOException, InterruptedException {
        return driver.client().post(trip.path() + "/complete", null, driver.csrf());
    }

    private static HttpResponse<byte[]> content(Session driver, long photo) throws IOException, InterruptedException {
        return driver.client().getBytes(contentPath(photo));
    }

    private static String contentPath(long photo) {
        return "/api/photos/" + photo + "/content";
    }

    private long createCar(String number) {
        return jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES ('Toyota', 'Camry', ?, 70, 59.934300, 30.335100, 12.00, true, true) RETURNING id
                """, Long.class, number);
    }

    private long seedCompleted(Session driver, long car, OffsetDateTime started) {
        long booking = jdbc.queryForObject("""
                INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                VALUES (?, ?, ?, ?, 'COMPLETED') RETURNING id
                """, Long.class, driver.id(), car, started.minusMinutes(1), started.plusMinutes(9));
        return jdbc.queryForObject("""
                INSERT INTO trips (booking_id, started_at, price_per_minute, finished_at, total_cost, end_latitude, end_longitude)
                VALUES (?, ?, 12.00, ?, 24.00, 59.93, 30.33) RETURNING id
                """, Long.class, booking, started, started.plusSeconds(61));
    }

    private boolean isLocked(Fixture trip) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_locked FROM cars WHERE id = ?", Boolean.class, trip.carId()));
    }

    private long countAfter(Fixture trip) {
        return jdbc.queryForObject("SELECT count(*) FROM photos WHERE trip_id = ? AND kind = 'AFTER'", Long.class, trip.id());
    }

    private void assertRemainsActiveAndOpen(Fixture trip) {
        assertThat(isLocked(trip)).isFalse();
        assertThat(jdbc.queryForMap("SELECT finished_at,total_cost,end_latitude,end_longitude FROM trips WHERE id = ?", trip.id()))
                .containsEntry("finished_at", null).containsEntry("total_cost", null)
                .containsEntry("end_latitude", null).containsEntry("end_longitude", null);
    }

    private Session signIn(String name) throws Exception {
        var client = new ApiTestClient(port);
        var csrf = response(client.get("/api/auth/csrf"), 200);
        Map<String, String> credentials = Map.of("email", name + "@example.test", "password", "test-completion-password");
        String registration = json.writeValueAsString(Map.of("name", "Driver", "email", credentials.get("email"),
                "password", credentials.get("password")));
        long id = response(client.post("/api/auth/register", registration, csrf), 201).path("id").asLong();
        assertThat(client.post("/api/auth/login", json.writeValueAsString(credentials), csrf).statusCode()).isEqualTo(200);
        return new Session(client, response(client.get("/api/auth/csrf"), 200), id);
    }

    private List<Long> history(Session driver, String query) throws Exception {
        List<Long> ids = new ArrayList<>();
        response(driver.client().get("/api/trips" + query), 200).forEach(item -> ids.add(item.path("tripId").asLong()));
        return ids;
    }

    private static Photo image(String format) throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), format, bytes)).isTrue();
        return new Photo("photo." + format, bytes.toByteArray());
    }

    private JsonNode response(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("response: %s", response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response(response, status).path("code").asString()).isEqualTo(code);
    }

    private record Session(ApiTestClient client, JsonNode csrf, long id) {
    }

    private record Fixture(Session owner, long carId, long id, long beforeId) {
        String path() {
            return "/api/trips/" + id;
        }
    }
}
