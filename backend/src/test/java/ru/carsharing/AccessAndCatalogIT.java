package ru.carsharing;

import java.io.IOException;
import java.net.HttpCookie;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "carsharing.booking.expiry-interval=1h"})
@ActiveProfiles("test")
@Import(PostgresTestConfiguration.class)
class AccessAndCatalogIT {

    private static final String PASSWORD = "test-password-42";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JsonMapper json;

    @Autowired
    private PasswordEncoder passwords;

    @LocalServerPort
    private int port;

    private ApiTestClient client;

    @BeforeEach
    void createClient() {
        client = new ApiTestClient(port);
    }

    @Test
    void registersNormalizesEmailAndSignsInWithANewSession() throws Exception {
        JsonNode csrf = csrfToken();
        String originalSession = sessionId();
        var registered = register("  Анна  ", "  ANNA@example.test  ", csrf);
        assertThat(registered.statusCode()).isEqualTo(201);
        JsonNode profile = json.readTree(registered.body());
        assertThat(profile.size()).isEqualTo(3);
        assertThat(profile.path("id").asLong()).isPositive();
        assertThat(profile.path("name").asText()).isEqualTo("Анна");
        assertThat(profile.path("email").asText()).isEqualTo("anna@example.test");
        assertError(get("/api/me"), 401, "AUTH_REQUIRED");

        assertError(register("Другое имя", "Anna@example.test", csrf), 409, "EMAIL_ALREADY_REGISTERED");
        String hash = jdbc.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class,
                "anna@example.test");
        assertThat(hash).isNotEqualTo(PASSWORD);
        assertThat(passwords.matches(PASSWORD, hash)).isTrue();

        var wrongPassword = login("anna@example.test", "wrong-password", csrf);
        var unknownEmail = login("unknown@example.test", PASSWORD, csrf);
        assertError(wrongPassword, 401, "INVALID_CREDENTIALS");
        assertThat(unknownEmail.statusCode()).isEqualTo(401);
        assertThat(unknownEmail.body()).isEqualTo(wrongPassword.body());

        var loggedIn = login("ANNA@example.test", PASSWORD, csrf);
        assertThat(loggedIn.statusCode()).isEqualTo(200);
        assertThat(loggedIn.headers().firstValue("Set-Cookie")).hasValueSatisfying(
                cookie -> assertThat(cookie).contains("HttpOnly", "SameSite=Lax"));
        assertThat(sessionId()).isNotEqualTo(originalSession);
        var me = get("/api/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json.readTree(me.body())).isEqualTo(profile);
    }

    @Test
    void validatesCsrfAndInvalidatesSessionOnLogout() throws Exception {
        assertError(register("Мария", "maria@example.test", null), 403, "INVALID_CSRF_TOKEN");
        JsonNode beforeLogin = signIn("maria@example.test");
        assertError(sendPost("/api/auth/logout", null, beforeLogin), 403, "INVALID_CSRF_TOKEN");
        JsonNode afterLogin = csrfToken();
        assertError(sendPost("/api/auth/logout", null, null), 403, "INVALID_CSRF_TOKEN");

        String formerSession = sessionId();
        var loggedOut = sendPost("/api/auth/logout", null, afterLogin);
        assertThat(loggedOut.statusCode()).isEqualTo(204);
        assertThat(loggedOut.headers().firstValue("Set-Cookie")).hasValueSatisfying(
                header -> {
                    HttpCookie cookie = HttpCookie.parse(header).getFirst();
                    assertThat(cookie.getName()).isEqualTo("JSESSIONID");
                    assertThat(cookie.hasExpired()).isTrue();
                });
        assertError(get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(get("/api/cars"), 401, "AUTH_REQUIRED");
        var replay = client.request("/api/me").header("Cookie", "JSESSIONID=" + formerSession).GET().build();
        assertError(HttpClient.newHttpClient().send(replay, HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
    }

    @Test
    void listsOnlyAvailableCarsAndCombinesFilters() throws Exception {
        assertError(get("/api/cars"), 401, "AUTH_REQUIRED");
        signIn("catalog@example.test");
        long available = createCar("CAT-1", "Toyota", "Catalog Camry", 1200, true);
        long expensive = createCar("CAT-2", "Toyota", "Catalog Camry", 1350, true);
        long otherModel = createCar("CAT-3", "Toyota", "Yaris", 1100, true);
        long reserved = createCar("CAT-4", "Toyota", "Catalog Camry", 900, true);
        long rented = createCar("CAT-5", "Toyota", "Catalog Camry", 800, true);
        long unavailable = createCar("CAT-6", "Toyota", "Catalog Camry", 1000, false);
        long otherBrand = createCar("CAT-7", "Mazda", "Catalog Camry", 1100, true);
        long expiredBooking = occupyCar(reserved, "reserved@example.test", "ACTIVE");
        long completedBooking = occupyCar(rented, "rented@example.test", "COMPLETED");
        jdbc.update("INSERT INTO trips (booking_id, started_at, price_per_minute) VALUES (?, CURRENT_TIMESTAMP, 8.00)",
                completedBooking);

        assertThat(carIds("/api/cars")).contains(available, expensive, otherModel, otherBrand)
                .doesNotContain(reserved, rented, unavailable);
        assertThat(carIds("/api/cars?brand=%20toyota%20&model=CATALOG%20CAMRY&maxPricePerMinute=12.00"))
                .containsExactly(available);
        assertThat(carIds("/api/cars?brand=Toyota&model=Unknown")).isEmpty();
        assertThat(availability(available)).isEqualTo("AVAILABLE");
        assertThat(availability(reserved)).isEqualTo("RESERVED");
        assertThat(availability(rented)).isEqualTo("RENTED");
        assertThat(availability(unavailable)).isEqualTo("UNAVAILABLE");

        jdbc.update("UPDATE bookings SET status = 'EXPIRED' WHERE id = ?", expiredBooking);
        assertThat(carIds("/api/cars?brand=Toyota&model=Catalog%20Camry&maxPricePerMinute=12"))
                .containsExactlyInAnyOrder(available, reserved);
    }

    @Test
    void reportsInvalidInputAndMissingCars() throws Exception {
        JsonNode csrf = csrfToken();
        assertError(register("  ", "invalid", csrf), 400, "INVALID_REQUEST");
        assertError(sendPost("/api/auth/register", "{", csrf), 400, "INVALID_REQUEST");
        var plainText = client.request("/api/auth/register")
                .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        assertError(client.send(plainText), 415, "UNSUPPORTED_MEDIA_TYPE");
        signIn("validation@example.test");
        assertError(get("/api/cars?maxPricePerMinute=-1"), 400, "INVALID_REQUEST");
        assertError(get("/api/cars?maxPricePerMinute=abc"), 400, "INVALID_REQUEST");
        assertError(get("/api/cars?model=%20"), 400, "INVALID_REQUEST");
        assertError(get("/api/cars/0"), 400, "INVALID_REQUEST");
        assertError(get("/api/cars/999999"), 404, "CAR_NOT_FOUND");
    }

    private JsonNode signIn(String email) throws IOException, InterruptedException {
        JsonNode csrf = csrfToken();
        assertThat(register("Тестовый пользователь", email, csrf).statusCode()).isEqualTo(201);
        assertThat(login(email, PASSWORD, csrf).statusCode()).isEqualTo(200);
        return csrf;
    }

    private HttpResponse<String> register(String name, String email, JsonNode csrf) throws IOException, InterruptedException {
        return sendPost("/api/auth/register", json.writeValueAsString(Map.of(
                "name", name, "email", email, "password", PASSWORD)), csrf);
    }

    private HttpResponse<String> login(String email, String password, JsonNode csrf) throws IOException, InterruptedException {
        return sendPost("/api/auth/login", json.writeValueAsString(Map.of("email", email, "password", password)), csrf);
    }

    private JsonNode csrfToken() throws IOException, InterruptedException {
        var response = get("/api/auth/csrf");
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private String sessionId() {
        return client.sessionId();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.get(path);
    }

    private HttpResponse<String> sendPost(String path, String body, JsonNode csrf) throws IOException, InterruptedException {
        return client.post(path, body, csrf);
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode error = json.readTree(response.body());
        assertThat(error.path("status").asInt()).isEqualTo(status);
        assertThat(error.path("code").asText()).isEqualTo(code);
    }

    private List<Long> carIds(String path) throws IOException, InterruptedException {
        var response = get(path);
        assertThat(response.statusCode()).isEqualTo(200);
        List<Long> ids = new ArrayList<>();
        json.readTree(response.body()).forEach(car -> ids.add(car.path("id").asLong()));
        return ids;
    }

    private String availability(long carId) throws IOException, InterruptedException {
        var response = get("/api/cars/" + carId);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).path("availability").asText();
    }

    private long createCar(String number, String brand, String model, int priceInKopecks, boolean serviceable) {
        return jdbc.queryForObject("""
                INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude,
                    price_per_minute, is_serviceable, is_locked)
                VALUES (?, ?, ?, 75, 59.934300, 30.335100, ? / 100.0, ?, true) RETURNING id
                """, Long.class, brand, model, number, priceInKopecks, serviceable);
    }

    private long occupyCar(long car, String email, String status) {
        long user = jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, created_at)
                VALUES ('Владелец', ?, 'test-hash', CURRENT_TIMESTAMP) RETURNING id
                """, Long.class, email);
        return jdbc.queryForObject("""
                INSERT INTO bookings (user_id, car_id, created_at, expires_at, status)
                VALUES (?, ?, CURRENT_TIMESTAMP - interval '20 minutes', CURRENT_TIMESTAMP - interval '10 minutes', ?)
                RETURNING id
                """, Long.class, user, car, status);
    }
}
