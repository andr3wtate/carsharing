package ru.carsharing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

final class ApiTestClient {

    private final int port;
    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

    ApiTestClient(int port) {
        this.port = port;
    }

    HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return send(request(path).GET().build());
    }

    HttpResponse<byte[]> getBytes(String path) throws IOException, InterruptedException {
        return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<String> post(String path, String body, JsonNode csrf) throws IOException, InterruptedException {
        var request = request(path);
        if (csrf != null) {
            request.header(csrf.path("headerName").asString(), csrf.path("token").asString());
        }
        var payload = HttpRequest.BodyPublishers.noBody();
        if (body != null) {
            request.header("Content-Type", "application/json");
            payload = HttpRequest.BodyPublishers.ofString(body);
        }
        return send(request.POST(payload).build());
    }

    HttpResponse<String> put(String path, String body, JsonNode csrf) throws IOException, InterruptedException {
        return send(withCsrf(request(path), csrf).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    HttpResponse<String> photos(String path, JsonNode csrf, Photo... files) throws IOException, InterruptedException {
        var body = new ByteArrayOutputStream();
        String boundary = UUID.randomUUID().toString();
        for (Photo photo : files) {
            String part = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"; filename=\""
                    + photo.name() + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
            body.writeBytes(part.getBytes(StandardCharsets.UTF_8));
            body.writeBytes(photo.bytes());
            body.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return send(withCsrf(request(path), csrf).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build());
    }

    private static HttpRequest.Builder withCsrf(HttpRequest.Builder request, JsonNode csrf) {
        return request.header(csrf.path("headerName").asString(), csrf.path("token").asString());
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    String sessionId() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("JSESSIONID"))
                .findFirst().orElseThrow().getValue();
    }

    record Photo(String name, byte[] bytes) {
    }
}
