package ru.carsharing;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.JsonNode;

final class StompTestSocket implements AutoCloseable, WebSocket.Listener {

    private final BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
    private final CompletableFuture<Integer> closed = new CompletableFuture<>();
    private final StringBuilder incoming = new StringBuilder();
    private WebSocket socket;

    static StompTestSocket handshake(int port, String session, String origin) throws Exception {
        var peer = new StompTestSocket();
        var handshake = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5)).subprotocols("v12.stomp");
        if (session != null) {
            handshake.header("Cookie", "JSESSIONID=" + session);
        }
        if (origin != null) {
            handshake.header("Origin", origin);
        }
        peer.socket = handshake.buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), peer)
                .get(10, TimeUnit.SECONDS);
        return peer;
    }

    void connect(JsonNode csrf) throws Exception {
        String header = csrf == null ? "" : csrf.path("headerName").asString() + ":" + csrf.path("token").asString() + "\n";
        send("CONNECT\naccept-version:1.2\nhost:127.0.0.1\nheart-beat:0,0\n" + header + "\n");
    }

    void subscribe(String id, String destination) throws Exception {
        send("SUBSCRIBE\nid:" + id + "\ndestination:" + destination + "\n\n");
    }

    void send(String frame) throws Exception {
        socket.sendText(frame + '\0', true).get(5, TimeUnit.SECONDS);
    }

    Frame next() throws InterruptedException {
        return frames.poll(5, TimeUnit.SECONDS);
    }

    Frame poll(Duration timeout) throws InterruptedException {
        return frames.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    int awaitClose() throws Exception {
        return closed.get(5, TimeUnit.SECONDS);
    }

    @Override
    public void onOpen(WebSocket socket) {
        socket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
        incoming.append(data);
        int end;
        while ((end = incoming.indexOf("\0")) >= 0) {
            String text = incoming.substring(0, end).stripLeading();
            incoming.delete(0, end + 1);
            if (!text.isEmpty()) {
                int commandEnd = text.indexOf('\n');
                int bodyStart = text.indexOf("\n\n");
                frames.add(new Frame(text.substring(0, commandEnd), text.substring(bodyStart + 2)));
            }
        }
        socket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
        closed.complete(statusCode);
        return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable failure) {
        closed.completeExceptionally(failure);
    }

    @Override
    public void close() {
        if (socket != null) {
            socket.abort();
        }
    }

    record Frame(String command, String body) {
    }
}
