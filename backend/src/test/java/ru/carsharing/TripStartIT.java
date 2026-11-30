package ru.carsharing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Arrays;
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
class TripStartIT {

    private static final String CAR_LOCK = "SELECT id FROM cars WHERE id = ? FOR UPDATE";

    @TempDir
    static Path storageRoot;

    @DynamicPropertySource
    static void photoDirectory(DynamicPropertyRegistry registry) {
        registry.add("carsharing.photos.directory", () -> directory().toString());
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
    void opensStoresPrivatePhotosAndStartsWithTheCurrentTariff() throws Exception {
        Fixture fixture = book("successful-start");
        open(fixture);
        open(fixture);
        assertThat(jdbc.queryForObject("SELECT is_locked FROM cars WHERE id = ?", Boolean.class, fixture.carId())).isFalse();

        byte[] png = image("png");
        byte[] jpeg = image("jpeg");
        var uploaded = response(upload(fixture, new Photo("../wrong.txt", png), new Photo("photo.png", jpeg)), 201);
        assertThat(uploaded.size()).isEqualTo(2);
        long pngId = uploaded.get(0).path("photoId").asLong();
        long jpegId = uploaded.get(1).path("photoId").asLong();
        String pngKey = assertPhoto(fixture, pngId, ".png", png);
        assertPhoto(fixture, jpegId, ".jpg", jpeg);
        assertThat(fixture.session().client().get("/" + pngKey).statusCode()).isEqualTo(404);

        jdbc.update("UPDATE cars SET price_per_minute = 13.75 WHERE id = ?", fixture.carId());
        var started = response(start(fixture), 201);
        long tripId = started.path("tripId").asLong();
        assertThat(started.path("pricePerMinute").decimalValue()).isEqualByComparingTo("13.75");
        assertThat(status(fixture)).isEqualTo("COMPLETED");
        assertThat(tripCount(fixture)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT finished_at IS NULL FROM trips WHERE id = ?", Boolean.class, tripId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT started_at FROM trips WHERE id = ?", OffsetDateTime.class, tripId))
                .isEqualTo(OffsetDateTime.parse(started.path("startedAt").asString()));
        assertThat(response(fixture.session().client().get("/api/cars/" + fixture.carId()), 200)
                .path("availability").asString()).isEqualTo("RENTED");

        jdbc.update("UPDATE cars SET price_per_minute = 99.99 WHERE id = ?", fixture.carId());
        assertThat(jdbc.queryForObject("SELECT price_per_minute FROM trips WHERE id = ?", BigDecimal.class, tripId))
                .isEqualByComparingTo("13.75");
        assertPhoto(fixture, pngId, ".png", png);
        assertError(start(fixture), 409, "BOOKING_COMPLETED");
    }

    @Test
    void requiresTheOwnerAnUnlockedCarAPhotoAndAnUnexpiredBooking() throws Exception {
        Fixture fixture = book("requirements");
        var stranger = new Fixture(signIn("stranger"), fixture.carId(), fixture.bookingId());
        var sample = new Photo("a.png", image("png"));

        assertError(setLock(stranger, false), 403, "ACCESS_DENIED");
        assertError(upload(stranger, sample), 403, "ACCESS_DENIED");
        assertError(start(stranger), 403, "ACCESS_DENIED");
        assertError(setLock(fixture, true), 400, "INVALID_REQUEST");
        assertError(upload(fixture, sample), 409, "CAR_LOCKED");
        assertError(start(fixture), 409, "CAR_LOCKED");

        open(fixture);
        assertError(start(fixture), 409, "BEFORE_PHOTO_REQUIRED");
        response(upload(fixture, sample), 201);
        jdbc.update("UPDATE cars SET is_locked = true WHERE id = ?", fixture.carId());
        assertError(start(fixture), 409, "CAR_LOCKED");
        open(fixture);
        expireDeadline(fixture);
        assertError(setLock(fixture, false), 409, "BOOKING_EXPIRED");
        assertError(upload(fixture, sample), 409, "BOOKING_EXPIRED");
        assertError(start(fixture), 409, "BOOKING_EXPIRED");
        assertThat(tripCount(fixture)).isZero();
    }

    @Test
    void rejectsInvalidUploadsWithoutLosingPreviouslyStoredFiles() throws Exception {
        Fixture fixture = book("invalid-uploads");
        open(fixture);
        var valid = new Photo("valid.png", image("png"));
        response(upload(fixture, valid), 201);
        Set<String> before = filenames();

        assertError(upload(fixture, valid, new Photo("fake.png", new byte[]{1, 2, 3})), 415, "INVALID_PHOTO");
        assertError(upload(fixture, new Photo("large.jpg", new byte[10 * 1024 * 1024 + 1])), 413, "PHOTO_TOO_LARGE");
        assertError(upload(fixture, new Photo("empty.jpg", new byte[0])), 400, "EMPTY_PHOTO");
        assertThat(filenames()).isEqualTo(before);
        assertThat(photoCount(fixture)).isEqualTo(1);
    }

    @Test
    void rejectsIncompleteOrCorruptPngsWithoutCountingBeforePhotos() throws Exception {
        Fixture fixture = book("corrupt-before");
        open(fixture);
        Set<String> before = filenames();
        byte[] png = image("png");
        byte[] badCrc = png.clone();
        badCrc[png.length - 13] ^= 1;

        for (byte[] invalid : List.of(Arrays.copyOf(png, png.length - 12), badCrc, Arrays.copyOf(png, png.length + 1))) {
            assertError(upload(fixture, new Photo("invalid.png", invalid)), 415, "INVALID_PHOTO");
        }
        assertThat(photoCount(fixture)).isZero();
        assertThat(filenames()).isEqualTo(before);
        assertError(start(fixture), 409, "BEFORE_PHOTO_REQUIRED");
    }

    @Test
    void bookingOpenRejectsValuesOtherThanJsonFalse() throws Exception {
        Fixture fixture = book("strict-booking-lock");
        Session session = fixture.session();
        for (String body : List.of("{\"locked\":\"false\"}", "{\"locked\":0}", "{\"locked\":null}", "{}")) {
            assertError(session.client().put(fixture.path() + "/lock", body, session.csrf()), 400, "INVALID_REQUEST");
        }
        assertThat(jdbc.queryForObject("SELECT is_locked FROM cars WHERE id = ?", Boolean.class, fixture.carId())).isTrue();
        open(fixture);
    }

    @Test
    void reportsAnUnavailableStorageWithoutCreatingPhotoMetadata() throws Exception {
        Fixture fixture = book("broken-storage");
        open(fixture);
        Path directory = directory();
        Path backup = storageRoot.resolve("photos-backup");
        boolean existed = Files.exists(directory);
        if (existed) {
            Files.move(directory, backup);
        }
        try {
            Files.createFile(directory);
            assertError(upload(fixture, new Photo("image.png", image("png"))), 503, "PHOTO_STORAGE_UNAVAILABLE");
            assertThat(photoCount(fixture)).isZero();
        } finally {
            Files.deleteIfExists(directory);
            if (existed) {
                Files.move(backup, directory);
            }
        }
    }

    @Test
    void removesNewFilesWhenTheBookingExpiresBeforePhotoMetadataCanCommit() throws Exception {
        Fixture fixture = book("upload-at-deadline");
        open(fixture);
        Set<String> before = filenames();
        var photo = new Photo("a.png", image("png"));

        try (var lock = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(lock, CAR_LOCK, fixture.carId());
            var upload = worker.submit(() -> upload(fixture, photo));
            try {
                awaitWaiters(jdbc, holder, 1);
                assertThat(filenames()).hasSize(before.size() + 1);
                assertThat(photoCount(fixture)).isZero();
                expireDeadline(fixture);
            } finally {
                lock.rollback();
            }
            assertError(upload.get(10, TimeUnit.SECONDS), 409, "BOOKING_EXPIRED");
        }
        assertThat(photoCount(fixture)).isZero();
        assertThat(filenames()).isEqualTo(before);
    }

    @Test
    void twoRequestsStartExactlyOneTripUnderPostgresRowLocks() throws Exception {
        Fixture fixture = prepared("concurrent-start");

        try (var lock = dataSource.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            int holder = hold(lock, CAR_LOCK, fixture.carId());
            var first = pool.submit(() -> start(fixture));
            var second = pool.submit(() -> start(fixture));
            try {
                awaitWaiters(jdbc, holder, 2);
            } finally {
                lock.rollback();
            }
            var left = first.get(10, TimeUnit.SECONDS);
            var right = second.get(10, TimeUnit.SECONDS);
            assertThat(List.of(left.statusCode(), right.statusCode())).containsExactlyInAnyOrder(201, 409);
            assertError(left.statusCode() == 409 ? left : right, 409, "BOOKING_COMPLETED");
        }
        assertThat(status(fixture)).isEqualTo("COMPLETED");
        assertThat(tripCount(fixture)).isEqualTo(1);
    }

    @Test
    void startRechecksTheDeadlineAfterWaitingForTheCar() throws Exception {
        Fixture fixture = prepared("start-at-deadline");
        try (var lock = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(lock, CAR_LOCK, fixture.carId());
            var start = worker.submit(() -> start(fixture));
            try {
                awaitWaiters(jdbc, holder, 1);
                expireDeadline(fixture);
            } finally {
                lock.rollback();
            }
            assertError(start.get(10, TimeUnit.SECONDS), 409, "BOOKING_EXPIRED");
        }
        assertThat(tripCount(fixture)).isZero();
        assertThat(status(fixture)).isEqualTo("ACTIVE");
    }

    @Test
    void rollsBackTheBookingStatusWhenPostgresRejectsTheTripInsert() throws Exception {
        Fixture fixture = prepared("rollback-start");
        jdbc.execute("ALTER TABLE trips ADD CONSTRAINT it_reject_start CHECK (booking_id <> " + fixture.bookingId() + ") NOT VALID");
        try {
            assertThat(start(fixture).statusCode()).isEqualTo(500);
            assertThat(status(fixture)).isEqualTo("ACTIVE");
            assertThat(tripCount(fixture)).isZero();
            assertThat(photoCount(fixture)).isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE trips DROP CONSTRAINT it_reject_start");
        }
        response(start(fixture), 201);
    }

    private Fixture prepared(String name) throws IOException, InterruptedException {
        Fixture fixture = book(name);
        open(fixture);
        response(upload(fixture, new Photo("a.png", image("png"))), 201);
        return fixture;
    }

    private Fixture book(String name) throws IOException, InterruptedException {
        Session session = signIn(name);
        long car = jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES ('Trip', 'Test', ?, 70, 59.934300, 30.335100, 12.00, true, true) RETURNING id
                """, Long.class, name);
        long booking = response(session.client().post("/api/bookings", "{\"carId\":" + car + "}", session.csrf()), 201)
                .path("bookingId").asLong();
        return new Fixture(session, car, booking);
    }

    private Session signIn(String name) throws IOException, InterruptedException {
        var client = new ApiTestClient(port);
        JsonNode csrf = response(client.get("/api/auth/csrf"), 200);
        String credentials = "\"email\":\"" + name + "@example.test\",\"password\":\"test-photo-password\"";
        response(client.post("/api/auth/register", "{\"name\":\"Driver\"," + credentials + "}", csrf), 201);
        assertThat(client.post("/api/auth/login", "{" + credentials + "}", csrf).statusCode()).isEqualTo(200);
        return new Session(client, response(client.get("/api/auth/csrf"), 200));
    }

    private void open(Fixture fixture) throws IOException, InterruptedException {
        assertThat(response(setLock(fixture, false), 200).path("locked").asBoolean()).isFalse();
    }

    private static HttpResponse<String> setLock(Fixture fixture, boolean locked) throws IOException, InterruptedException {
        Session session = fixture.session();
        return session.client().put(fixture.path() + "/lock", "{\"locked\":" + locked + "}", session.csrf());
    }

    private static HttpResponse<String> upload(Fixture fixture, Photo... files) throws IOException, InterruptedException {
        Session session = fixture.session();
        return session.client().photos(fixture.path() + "/photos", session.csrf(), files);
    }

    private static HttpResponse<String> start(Fixture fixture) throws IOException, InterruptedException {
        return fixture.session().client().post("/api/trips", "{\"bookingId\":" + fixture.bookingId() + "}", fixture.session().csrf());
    }

    private static byte[] image(String type) throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), type, bytes)).isTrue();
        return bytes.toByteArray();
    }

    private String assertPhoto(Fixture fixture, long id, String extension, byte[] data) throws IOException {
        var row = jdbc.queryForMap("SELECT booking_id, trip_id, kind, storage_key FROM photos WHERE id = ?", id);
        assertThat(row).containsEntry("booking_id", fixture.bookingId()).containsEntry("trip_id", null)
                .containsEntry("kind", "BEFORE");
        String key = (String) row.get("storage_key");
        assertThat(key).matches("[a-f0-9-]{36}\\" + extension);
        assertThat(Files.readAllBytes(directory().resolve(key))).isEqualTo(data);
        return key;
    }

    private JsonNode response(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("response: %s", response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response(response, status).path("code").asString()).isEqualTo(code);
    }

    private static Path directory() {
        return storageRoot.resolve("photos");
    }

    private static Set<String> filenames() throws IOException {
        if (Files.notExists(directory())) {
            return Set.of();
        }
        try (var entries = Files.list(directory())) {
            return entries.map(path -> path.getFileName().toString()).collect(Collectors.toUnmodifiableSet());
        }
    }

    private long photoCount(Fixture fixture) {
        return jdbc.queryForObject("SELECT count(*) FROM photos WHERE booking_id = ?", Long.class, fixture.bookingId());
    }

    private long tripCount(Fixture fixture) {
        return jdbc.queryForObject("SELECT count(*) FROM trips WHERE booking_id = ?", Long.class, fixture.bookingId());
    }

    private String status(Fixture fixture) {
        return jdbc.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, fixture.bookingId());
    }

    private void expireDeadline(Fixture fixture) {
        jdbc.update("UPDATE bookings SET expires_at = clock_timestamp() WHERE id = ?", fixture.bookingId());
    }

    private record Fixture(Session session, long carId, long bookingId) {
        String path() {
            return "/api/bookings/" + bookingId;
        }
    }

    private record Session(ApiTestClient client, JsonNode csrf) {
    }
}
