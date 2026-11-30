package ru.carsharing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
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
class ActiveTripIT {

    private static final String CAR_LOCK = "SELECT id FROM cars WHERE id = ? FOR UPDATE";
    private static final String FINISH = """
            UPDATE trips SET finished_at = clock_timestamp(), total_cost = 12.00,
                end_latitude = 59.934300, end_longitude = 30.335100 WHERE id = ?
            """;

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
    void readsTheTripAndKeepsChargingWhileTemporarilyLocked() throws Exception {
        Fixture trip = active("trip-pricing");
        JsonNode initial = response(trip.owner().client().get(trip.path()), 200);
        assertThat(initial.path("tripId").asLong()).isEqualTo(trip.id());
        assertThat(initial.path("car").path("id").asLong()).isEqualTo(trip.carId());
        assertThat(initial.path("car").path("brand").asString()).isEqualTo("Toyota");
        assertThat(initial.path("car").path("model").asString()).isEqualTo("Camry");
        assertThat(initial.path("car").path("carNumber").asString()).isEqualTo("trip-pricing");
        assertThat(initial.path("durationSeconds").decimalValue()).isPositive();
        assertThat(initial.path("currentCost").decimalValue()).isEqualByComparingTo("12.00");
        assertThat(initial.path("locked").asBoolean()).isFalse();

        assertThat(response(lock(trip.owner(), trip, true), 200).path("locked").asBoolean()).isTrue();
        assertThat(response(lock(trip.owner(), trip, true), 200).path("locked").asBoolean()).isTrue();
        assertThat(startedAt(trip)).isEqualTo(OffsetDateTime.parse(initial.path("startedAt").asString()));
        jdbc.update("UPDATE cars SET price_per_minute = 90.00 WHERE id = ?", trip.carId());
        jdbc.update("UPDATE trips SET started_at = clock_timestamp() - INTERVAL '620 seconds' WHERE id = ?", trip.id());
        var locked = response(trip.owner().client().get(trip.path()), 200);
        assertThat(locked.path("durationSeconds").decimalValue()).isGreaterThanOrEqualTo(BigDecimal.valueOf(620));
        assertThat(locked.path("pricePerMinute").decimalValue()).isEqualByComparingTo("12.00");
        assertThat(locked.path("currentCost").decimalValue()).isEqualByComparingTo("132.00");
        assertThat(locked.path("locked").asBoolean()).isTrue();
        assertThat(response(trip.owner().client().get("/api/cars/" + trip.carId()), 200)
                .path("availability").asString()).isEqualTo("RENTED");

        assertThat(response(lock(trip.owner(), trip, false), 200).path("locked").asBoolean()).isFalse();
        assertThat(response(lock(trip.owner(), trip, false), 200).path("locked").asBoolean()).isFalse();
        assertThat(startedAt(trip)).isEqualTo(OffsetDateTime.parse(locked.path("startedAt").asString()));
        assertThat(jdbc.queryForObject("SELECT finished_at IS NULL FROM trips WHERE id = ?", Boolean.class, trip.id())).isTrue();
    }

    @Test
    void tripLockRequiresAJsonBoolean() throws Exception {
        Fixture trip = active("strict-trip-lock");
        Session owner = trip.owner();
        assertThat(response(lock(owner, trip, true), 200).path("locked").asBoolean()).isTrue();

        for (String body : List.of("{\"locked\":\"false\"}", "{\"locked\":0}", "{\"locked\":null}",
                "{\"locked\":[]}", "{\"locked\":{}}", "{}")) {
            assertError(owner.client().put(trip.path() + "/lock", body, owner.csrf()), 400, "INVALID_REQUEST");
        }
        assertThat(response(owner.client().get(trip.path()), 200).path("locked").asBoolean()).isTrue();
        assertThat(response(lock(owner, trip, false), 200).path("locked").asBoolean()).isFalse();
    }

    @Test
    void storesValidatedCoordinatesAndReturnsThePersistedPrecision() throws Exception {
        Fixture trip = active("trip-coordinates");
        var coordinates = response(location(trip.owner(), trip, "{\"latitude\":59.9123459,\"longitude\":30.1234561}"), 200);
        assertThat(coordinates.path("latitude").decimalValue()).isEqualByComparingTo("59.912346");
        assertThat(coordinates.path("longitude").decimalValue()).isEqualByComparingTo("30.123456");
        var car = response(trip.owner().client().get(trip.path()), 200).path("car");
        assertThat(car.path("latitude").decimalValue()).isEqualByComparingTo("59.912346");
        assertThat(car.path("longitude").decimalValue()).isEqualByComparingTo("30.123456");

        response(location(trip.owner(), trip, "{\"latitude\":-90,\"longitude\":180}"), 200);
        assertError(location(trip.owner(), trip, "{\"latitude\":90.000001,\"longitude\":30}"), 400, "INVALID_REQUEST");
        assertError(location(trip.owner(), trip, "{\"latitude\":60,\"longitude\":-181}"), 400, "INVALID_REQUEST");
        assertError(location(trip.owner(), trip, "{\"latitude\":0}"), 400, "INVALID_REQUEST");
        var persisted = jdbc.queryForMap("SELECT latitude, longitude FROM cars WHERE id = ?", trip.carId());
        assertThat((BigDecimal) persisted.get("latitude")).isEqualByComparingTo("-90");
        assertThat((BigDecimal) persisted.get("longitude")).isEqualByComparingTo("180");
    }

    @Test
    void checksOwnershipAndRequiresAnActiveTrip() throws Exception {
        Fixture trip = active("trip-owner");
        Session stranger = signIn("trip-stranger");
        Set<String> before = filenames();
        assertError(new ApiTestClient(port).get(trip.path()), 401, "AUTH_REQUIRED");
        assertError(stranger.client().get(trip.path()), 403, "ACCESS_DENIED");
        assertError(lock(stranger, trip, true), 403, "ACCESS_DENIED");
        assertError(location(stranger, trip, "{\"latitude\":59.91,\"longitude\":30.31}"), 403, "ACCESS_DENIED");
        assertError(upload(stranger, trip, png()), 403, "ACCESS_DENIED");
        assertError(trip.owner().client().get("/api/trips/999999"), 404, "TRIP_NOT_FOUND");
        jdbc.update("UPDATE cars SET is_serviceable = false WHERE id = ?", trip.carId());
        assertError(lock(trip.owner(), trip, true), 409, "CAR_UNAVAILABLE");

        jdbc.update(FINISH, trip.id());
        assertThat(response(trip.owner().client().get(trip.path()), 200).path("totalCost").decimalValue())
                .isEqualByComparingTo("12.00");
        assertError(lock(trip.owner(), trip, true), 409, "TRIP_NOT_ACTIVE");
        assertError(location(trip.owner(), trip, "{\"latitude\":59.91,\"longitude\":30.31}"), 409, "TRIP_NOT_ACTIVE");
        assertError(upload(trip.owner(), trip, png()), 409, "TRIP_NOT_ACTIVE");
        assertThat(filenames()).isEqualTo(before);
        assertThat(photoCount(trip)).isZero();
    }

    @Test
    void keepsAfterPhotosPrivateAndAttachedToTheTripEvenWhenTheCarIsLocked() throws Exception {
        Fixture trip = active("trip-after");
        response(lock(trip.owner(), trip, true), 200);
        Photo file = png();
        var stored = response(upload(trip.owner(), trip, file), 201);
        assertThat(stored.size()).isEqualTo(1);
        long photoId = stored.get(0).path("photoId").asLong();
        assertThat(photoId).isPositive();
        var row = jdbc.queryForMap("SELECT kind, trip_id, booking_id, storage_key FROM photos WHERE id = ?", photoId);
        assertThat(row).containsEntry("kind", "AFTER").containsEntry("trip_id", trip.id()).containsEntry("booking_id", null);
        String key = (String) row.get("storage_key");
        assertThat(Files.readAllBytes(storageRoot.resolve(key))).isEqualTo(file.bytes());
        assertThat(trip.owner().client().get("/" + key).statusCode()).isEqualTo(404);
        assertThat(response(trip.owner().client().get(trip.path()), 200).path("locked").asBoolean()).isTrue();

        Set<String> before = filenames();
        assertError(upload(trip.owner(), trip, file, new Photo("fake.jpg", new byte[]{1, 2, 3})), 415, "INVALID_PHOTO");
        assertThat(photoCount(trip)).isEqualTo(1);
        assertThat(filenames()).isEqualTo(before);
    }

    @Test
    void serializesLockAndLocationChangesWithoutLosingEitherUpdate() throws Exception {
        Fixture trip = active("trip-parallel-updates");
        try (var blocker = dataSource.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            int holder = hold(blocker, CAR_LOCK, trip.carId());
            var lock = pool.submit(() -> lock(trip.owner(), trip, true));
            var location = pool.submit(() -> location(trip.owner(), trip, "{\"latitude\":59.92,\"longitude\":30.32}"));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                blocker.rollback();
            }
            response(lock.get(10, TimeUnit.SECONDS), 200);
            response(location.get(10, TimeUnit.SECONDS), 200);
        }
        var details = response(trip.owner().client().get(trip.path()), 200);
        assertThat(details.path("locked").asBoolean()).isTrue();
        assertThat(details.path("car").path("latitude").decimalValue()).isEqualByComparingTo("59.92");
        assertThat(details.path("car").path("longitude").decimalValue()).isEqualByComparingTo("30.32");
    }

    @Test
    void deletesStagedAfterFilesWhenTheTripFinishesBeforeAttach() throws Exception {
        Fixture trip = active("trip-after-at-finish");
        Photo file = png();
        Set<String> before = filenames();
        try (var blocker = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(blocker, "SELECT id FROM users WHERE id = ? FOR UPDATE", trip.owner().id());
            hold(blocker, CAR_LOCK, trip.carId());
            var upload = worker.submit(() -> upload(trip.owner(), trip, file));
            try {
                awaitWaiters(jdbc, holder, 1);
                assertThat(filenames()).hasSize(before.size() + 1);
                assertThat(photoCount(trip)).isZero();
                try (var finish = blocker.prepareStatement(FINISH)) {
                    finish.setLong(1, trip.id());
                    assertThat(finish.executeUpdate()).isEqualTo(1);
                }
                blocker.commit();
            } finally {
                blocker.rollback();
            }
            assertError(upload.get(10, TimeUnit.SECONDS), 409, "TRIP_NOT_ACTIVE");
        }
        assertThat(photoCount(trip)).isZero();
        assertThat(filenames()).isEqualTo(before);
    }

    private Fixture active(String name) throws IOException, InterruptedException {
        Session owner = signIn(name);
        long car = jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES ('Toyota', 'Camry', ?, 70, 59.934300, 30.335100, 12.00, true, false) RETURNING id
                """, Long.class, name);
        long id = jdbc.queryForObject("""
                WITH booking AS (
                    INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                    VALUES (?, ?, CURRENT_TIMESTAMP - INTERVAL '30 seconds', CURRENT_TIMESTAMP + INTERVAL '570 seconds',
                            'COMPLETED') RETURNING id
                )
                INSERT INTO trips (booking_id, started_at, price_per_minute)
                SELECT id, CURRENT_TIMESTAMP - INTERVAL '5 seconds', 12.00 FROM booking RETURNING trips.id
                """, Long.class, owner.id(), car);
        return new Fixture(owner, car, id);
    }

    private Session signIn(String name) throws IOException, InterruptedException {
        var client = new ApiTestClient(port);
        JsonNode csrf = response(client.get("/api/auth/csrf"), 200);
        String credentials = "\"email\":\"" + name + "@example.test\",\"password\":\"test-active-trip-password\"";
        long id = response(client.post("/api/auth/register", "{\"name\":\"Driver\"," + credentials + "}", csrf), 201)
                .path("id").asLong();
        assertThat(client.post("/api/auth/login", "{" + credentials + "}", csrf).statusCode()).isEqualTo(200);
        return new Session(client, response(client.get("/api/auth/csrf"), 200), id);
    }

    private static HttpResponse<String> lock(Session driver, Fixture trip, boolean locked) throws IOException, InterruptedException {
        return driver.client().put(trip.path() + "/lock", "{\"locked\":" + locked + "}", driver.csrf());
    }

    private static HttpResponse<String> location(Session driver, Fixture trip, String payload) throws IOException, InterruptedException {
        return driver.client().put(trip.path() + "/location", payload, driver.csrf());
    }

    private static HttpResponse<String> upload(Session driver, Fixture trip, Photo... files) throws IOException, InterruptedException {
        return driver.client().photos(trip.path() + "/photos", driver.csrf(), files);
    }

    private static Photo png() throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", bytes)).isTrue();
        return new Photo("after.png", bytes.toByteArray());
    }

    private OffsetDateTime startedAt(Fixture trip) {
        return jdbc.queryForObject("SELECT started_at FROM trips WHERE id = ?", OffsetDateTime.class, trip.id());
    }

    private long photoCount(Fixture trip) {
        return jdbc.queryForObject("SELECT count(*) FROM photos WHERE trip_id = ?", Long.class, trip.id());
    }

    private static Set<String> filenames() throws IOException {
        try (var entries = Files.list(storageRoot)) {
            return entries.map(path -> path.getFileName().toString()).collect(Collectors.toUnmodifiableSet());
        }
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

    private record Fixture(Session owner, long carId, long id) {
        String path() {
            return "/api/trips/" + id;
        }
    }
}
