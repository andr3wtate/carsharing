package ru.carsharing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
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
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.messaging.simp.user.UserDestinationResolver;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.carsharing.ApiTestClient.Photo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static ru.carsharing.PostgresLocks.awaitWaiters;
import static ru.carsharing.PostgresLocks.hold;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=100ms"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class NotificationsIT {

    private static final String CARS = "/topic/cars";
    private static final String BOOKINGS = "/user/queue/bookings";
    private static final String HOLD_CAR = "SELECT id FROM cars WHERE id = ? FOR UPDATE";
    private static final String CURRENT_RENTAL = "/api/me/current-rental";
    private static final Duration QUIET = Duration.ofMillis(350);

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

    @Autowired
    private SimpleBrokerMessageHandler broker;

    @Autowired
    private UserDestinationResolver userDestinations;

    @Autowired
    private SimpUserRegistry connectedUsers;

    @LocalServerPort
    private int port;

    @Test
    void restoresBookingAndTripAndNotifiesOnlyOnceForEachTransition() throws Exception {
        Session owner = login("ws-lifecycle-owner");
        Session other = login("ws-lifecycle-other");
        long car = car("WS-LIFECYCLE");
        assertError(new ApiTestClient(port).get(CURRENT_RENTAL), 401, "AUTH_REQUIRED");
        assertThat(current(owner).path("type").asString()).isEqualTo("NONE");

        long booking;
        try (var socket = connect(owner)) {
            socket.subscribe("map", CARS);
            awaitSubscriptions(CARS, 1);
            JsonNode created = book(owner, car, 201);
            booking = created.path("bookingId").asLong();
            assertCarEvent(socket, car, "RESERVED");
            JsonNode recovered = current(owner);
            assertThat(recovered.path("type").asString()).isEqualTo("BOOKING");
            assertThat(recovered.path("bookingId").asLong()).isEqualTo(booking);
            assertThat(recovered.path("carId").asLong()).isEqualTo(car);
            assertThat(recovered.path("expiresAt")).isEqualTo(created.path("expiresAt"));
            assertThat(recovered.path("serverTime").asString()).isNotBlank();
            assertThat(current(other).path("type").asString()).isEqualTo("NONE");
            book(owner, car, 200);
            assertThat(socket.poll(QUIET)).isNull();
        }

        awaitSubscriptions(CARS, 0);
        try (var restoredSocket = connect(owner)) {
            restoredSocket.subscribe("map", CARS);
            awaitSubscriptions(CARS, 1);
            assertThat(current(owner).path("bookingId").asLong()).isEqualTo(booking);
            response(owner.client().post("/api/bookings/" + booking + "/cancel", null, owner.csrf()), 200);
            assertCarEvent(restoredSocket, car, "AVAILABLE");
            assertThat(current(owner).path("type").asString()).isEqualTo("NONE");
            response(owner.client().post("/api/bookings/" + booking + "/cancel", null, owner.csrf()), 200);
            assertThat(restoredSocket.poll(QUIET)).isNull();

            long next = book(owner, car, 201).path("bookingId").asLong();
            assertCarEvent(restoredSocket, car, "RESERVED");
            prepare(owner, next);
            long trip = response(start(owner, next), 201).path("tripId").asLong();
            assertCarEvent(restoredSocket, car, "RENTED");
            JsonNode current = current(owner);
            assertThat(current.path("type").asString()).isEqualTo("TRIP");
            assertThat(current.path("tripId").asLong()).isEqualTo(trip);
            assertThat(current.path("carId").asLong()).isEqualTo(car);
            assertThat(current.has("bookingId")).isFalse();
            assertThat(current(other).path("type").asString()).isEqualTo("NONE");
            String tripPath = "/api/trips/" + trip;
            response(owner.client().photos(tripPath + "/photos", owner.csrf(), photo()), 201);
            JsonNode completed = response(owner.client().post(tripPath + "/complete", null, owner.csrf()), 200);
            assertCarEvent(restoredSocket, car, "AVAILABLE");
            assertThat(current(owner).path("type").asString()).isEqualTo("NONE");
            assertThat(response(owner.client().post(tripPath + "/complete", null, owner.csrf()), 200)).isEqualTo(completed);
            assertThat(restoredSocket.poll(QUIET)).isNull();
        }
    }

    @Test
    void deliversExpiryOnlyToItsOwnerAndHidesDueBookingsBeforeTheTimerRuns() throws Exception {
        Session owner = login("ws-expiry-owner");
        Session other = login("ws-expiry-other");
        long car = car("WS-EXPIRY");
        try (var ownerSocket = connect(owner); var otherSocket = connect(other)) {
            ownerSocket.subscribe("map", CARS);
            ownerSocket.subscribe("private", BOOKINGS);
            otherSocket.subscribe("map", CARS);
            otherSocket.subscribe("private", BOOKINGS);
            awaitSubscriptions(CARS, 2);
            awaitPrivateSubscription(owner);
            awaitPrivateSubscription(other);
            long booking = book(owner, car, 201).path("bookingId").asLong();
            assertCarEvent(ownerSocket, car, "RESERVED");
            assertCarEvent(otherSocket, car, "RESERVED");
            prepare(owner, booking);

            OffsetDateTime deadline;
            try (var blocker = dataSource.getConnection()) {
                hold(blocker, HOLD_CAR, car);
                try {
                    deadline = jdbc.queryForObject("UPDATE bookings SET expires_at = clock_timestamp() WHERE id = ? RETURNING expires_at",
                            OffsetDateTime.class, booking);
                    assertThat(current(owner).path("type").asString()).isEqualTo("NONE");
                    assertThat(jdbc.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, booking))
                            .isEqualTo("ACTIVE");
                    assertThat(ownerSocket.poll(QUIET)).isNull();
                } finally {
                    blocker.rollback();
                }
            }

            var first = event(ownerSocket);
            var second = event(ownerSocket);
            assertThat(List.of(first.path("type").asString(), second.path("type").asString()))
                    .containsExactlyInAnyOrder("booking.expired", "car.availability.changed");
            JsonNode expiry = first.path("type").asString().equals("booking.expired") ? first : second;
            assertThat(expiry.path("payload").size()).isEqualTo(2);
            assertThat(expiry.path("payload").path("bookingId").asLong()).isEqualTo(booking);
            assertThat(OffsetDateTime.parse(expiry.path("payload").path("expiredAt").asString())).isEqualTo(deadline);
            assertCarEvent(otherSocket, car, "AVAILABLE");
            assertThat(otherSocket.poll(QUIET)).isNull();
            assertThat(ownerSocket.poll(QUIET)).isNull();
            assertThat(jdbc.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, booking))
                    .isEqualTo("EXPIRED");
            assertThat(jdbc.queryForObject("SELECT is_locked FROM cars WHERE id = ?", Boolean.class, car)).isTrue();
        }
    }

    @Test
    void sendsNothingBeforeCommitOrWhenPostgresRejectsTheCommit() throws Exception {
        Session owner = login("ws-deferred-commit");
        long car = car("WS-COMMIT");
        long gate = car("WS-COMMIT-GATE");
        try (var socket = connect(owner)) {
            socket.subscribe("map", CARS);
            awaitSubscriptions(CARS, 1);
            long booking = book(owner, car, 201).path("bookingId").asLong();
            assertCarEvent(socket, car, "RESERVED");
            prepare(owner, booking);
            jdbc.execute("""
                    CREATE FUNCTION it_ws_start_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE reject_start boolean;
                    BEGIN
                        SELECT is_locked INTO reject_start FROM cars WHERE id = %d FOR UPDATE;
                        IF reject_start THEN RAISE EXCEPTION 'test rejection' USING ERRCODE = '23514'; END IF;
                        RETURN NEW;
                    END;
                    $$
                    """.formatted(gate));
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER it_ws_start_commit AFTER INSERT ON trips
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.booking_id = %d)
                    EXECUTE FUNCTION it_ws_start_commit()
                    """.formatted(booking));
            try {
                assertThat(startWaitingAtCommit(owner, booking, gate, socket).statusCode()).isEqualTo(500);
                assertThat(socket.poll(QUIET)).isNull();
                assertThat(current(owner).path("type").asString()).isEqualTo("BOOKING");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM trips WHERE booking_id = ?", Long.class, booking))
                        .isZero();

                jdbc.update("UPDATE cars SET is_locked = false WHERE id = ?", gate);
                response(startWaitingAtCommit(owner, booking, gate, socket), 201);
                assertCarEvent(socket, car, "RENTED");
                assertThat(current(owner).path("type").asString()).isEqualTo("TRIP");
            } finally {
                jdbc.execute("DROP TRIGGER it_ws_start_commit ON trips");
                jdbc.execute("DROP FUNCTION it_ws_start_commit()");
            }
        }
    }

    @Test
    void rejectsUnauthenticatedOriginsMissingCsrfAndUnapprovedStompCommands() throws Exception {
        Session driver = login("ws-security");
        assertHandshakeStatus(null, null, 401);
        assertHandshakeStatus(driver.client().sessionId(), "http://other.example.test", 403);
        try (var missingCsrf = StompTestSocket.handshake(port, driver.client().sessionId(), origin())) {
            missingCsrf.connect(null);
            assertNoSuccessfulFrame(missingCsrf);
            assertThat(connectedUsers.getUser(driver.email())).isNull();
        }
        try (var forbiddenQueue = connect(driver)) {
            forbiddenQueue.subscribe("bad", "/queue/bookings");
            assertNoSuccessfulFrame(forbiddenQueue);
            assertThat(subscriptionCount("/queue/bookings")).isZero();
        }
        try (var observer = connect(driver); var forbiddenSend = connect(driver)) {
            observer.subscribe("map", CARS);
            awaitSubscriptions(CARS, 1);
            forbiddenSend.send("SEND\ndestination:" + CARS + "\n\n{}");
            assertNoSuccessfulFrame(forbiddenSend);
            assertThat(observer.poll(QUIET)).isNull();
        }
    }

    @Test
    void closesWebSocketsOnLogoutAndOnSessionRotation() throws Exception {
        Session driver = login("ws-closing");
        try (var original = connect(driver)) {
            original.subscribe("map", CARS);
            awaitSubscriptions(CARS, 1);
            assertThat(driver.client().post("/api/auth/login", driver.credentials(), driver.csrf()).statusCode()).isEqualTo(200);
            assertThat(original.awaitClose()).isEqualTo(1008);
        }
        JsonNode csrf = response(driver.client().get("/api/auth/csrf"), 200);
        try (var later = connect(new Session(driver.client(), driver.email(), driver.credentials(), csrf))) {
            assertThat(driver.client().post("/api/auth/logout", null, csrf).statusCode()).isEqualTo(204);
            assertThat(later.awaitClose()).isEqualTo(1008);
        }
    }

    private HttpResponse<String> startWaitingAtCommit(Session owner, long booking, long gate, StompTestSocket socket) throws Exception {
        try (var blocker = dataSource.getConnection(); var worker = Executors.newSingleThreadExecutor()) {
            int holder = hold(blocker, HOLD_CAR, gate);
            var start = worker.submit(() -> start(owner, booking));
            try {
                awaitWaiters(jdbc, holder, 1);
                assertThat(current(owner).path("type").asString()).isEqualTo("BOOKING");
                assertThat(socket.poll(QUIET)).isNull();
            } finally {
                blocker.rollback();
            }
            return start.get(10, TimeUnit.SECONDS);
        }
    }

    private void assertHandshakeStatus(String session, String origin, int expected) {
        assertThatThrownBy(() -> StompTestSocket.handshake(port, session, origin))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(WebSocketHandshakeException.class)
                .satisfies(error -> assertThat(((WebSocketHandshakeException) error.getCause()).getResponse().statusCode())
                        .isEqualTo(expected));
    }

    private void awaitSubscriptions(String destination, int count) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(subscriptionCount(destination)).isEqualTo(count));
    }

    private void awaitPrivateSubscription(Session owner) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var result = userDestinations.resolveDestination(messageFor("/user/" + owner.email() + "/queue/bookings"));
            assertThat(result.getTargetDestinations()).hasSize(1);
            String destination = result.getTargetDestinations().iterator().next();
            assertThat(subscriptionCount(destination)).isEqualTo(1);
        });
    }

    private int subscriptionCount(String destination) {
        return broker.getSubscriptionRegistry().findSubscriptions(messageFor(destination)).size();
    }

    private static Message<byte[]> messageFor(String destination) {
        var headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        headers.setDestination(destination);
        return MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
    }

    private StompTestSocket connect(Session driver) throws Exception {
        StompTestSocket socket = StompTestSocket.handshake(port, driver.client().sessionId(), origin());
        try {
            socket.connect(driver.csrf());
            assertCommand(socket, "CONNECTED");
            return socket;
        } catch (Exception | AssertionError failure) {
            socket.close();
            throw failure;
        }
    }

    private String origin() {
        return "http://127.0.0.1:" + port;
    }

    private static StompTestSocket.Frame assertCommand(StompTestSocket socket, String expected) throws InterruptedException {
        var frame = socket.next();
        assertThat(frame).isNotNull();
        assertThat(frame.command()).as("STOMP body: %s", frame.body()).isEqualTo(expected);
        return frame;
    }

    private static void assertNoSuccessfulFrame(StompTestSocket socket) throws InterruptedException {
        var frame = socket.poll(QUIET);
        if (frame != null) {
            assertThat(frame.command()).isEqualTo("ERROR");
        }
    }

    private JsonNode event(StompTestSocket socket) throws InterruptedException {
        return json.readTree(assertCommand(socket, "MESSAGE").body());
    }

    private void assertCarEvent(StompTestSocket socket, long car, String availability) throws InterruptedException {
        JsonNode event = event(socket);
        assertThat(event.path("type").asString()).isEqualTo("car.availability.changed");
        JsonNode payload = event.path("payload");
        assertThat(payload.size()).isEqualTo(2);
        assertThat(payload.path("carId").asLong()).isEqualTo(car);
        assertThat(payload.path("availability").asString()).isEqualTo(availability);
    }

    private Session login(String name) throws Exception {
        var client = new ApiTestClient(port);
        JsonNode csrf = response(client.get("/api/auth/csrf"), 200);
        String email = name + "@example.test";
        String password = "test-websocket-password";
        response(client.post("/api/auth/register", json.writeValueAsString(Map.of("name", name, "email", email,
                "password", password)), csrf), 201);
        String credentials = json.writeValueAsString(Map.of("email", email, "password", password));
        assertThat(client.post("/api/auth/login", credentials, csrf).statusCode()).isEqualTo(200);
        return new Session(client, email, credentials, response(client.get("/api/auth/csrf"), 200));
    }

    private long car(String number) {
        return jdbc.queryForObject("""
                INSERT INTO cars (brand,model,car_number,fuel_level,latitude,longitude,price_per_minute,is_serviceable,is_locked)
                VALUES ('Toyota','Camry',?,70,59.934300,30.335100,12.00,true,true) RETURNING id
                """, Long.class, number);
    }

    private JsonNode current(Session owner) throws IOException, InterruptedException {
        return response(owner.client().get(CURRENT_RENTAL), 200);
    }

    private JsonNode book(Session owner, long car, int expected) throws IOException, InterruptedException {
        return response(owner.client().post("/api/bookings", "{\"carId\":" + car + "}", owner.csrf()), expected);
    }

    private void prepare(Session owner, long booking) throws IOException, InterruptedException {
        String path = "/api/bookings/" + booking;
        response(owner.client().put(path + "/lock", "{\"locked\":false}", owner.csrf()), 200);
        response(owner.client().photos(path + "/photos", owner.csrf(), photo()), 201);
    }

    private static HttpResponse<String> start(Session owner, long booking) throws IOException, InterruptedException {
        return owner.client().post("/api/trips", "{\"bookingId\":" + booking + "}", owner.csrf());
    }

    private static Photo photo() throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", bytes)).isTrue();
        return new Photo("photo.png", bytes.toByteArray());
    }

    private JsonNode response(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("response: %s", response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response(response, status).path("code").asString()).isEqualTo(code);
    }

    private record Session(ApiTestClient client, String email, String credentials, JsonNode csrf) {
    }
}
