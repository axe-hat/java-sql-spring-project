package com.hiring.sqlchallenge.e2e;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A real HTTP server on a free local port that plays the hiring API: a
 * registration endpoint and a webhook endpoint, each answering from a script of
 * responses, and recording every request it receives. Used by the end-to-end
 * tests so the whole application runs over real sockets, JSON and headers.
 */
public final class StubHiringApi implements AutoCloseable {

    public static final String REGISTER_PATH = "/hiring/generateWebhook/JAVA";
    public static final String WEBHOOK_PATH = "/hiring/testWebhook/JAVA";
    public static final String TOKEN = "stub-token-123";

    /** One request as the server received it. */
    public record Recorded(String method, String path, Map<String, List<String>> headers, String body) {
        public String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().get(0))
                    .findFirst().orElse(null);
        }
    }

    /** One scripted answer: a status and a JSON body, optionally after a delay. */
    public record Reply(int status, String body, long delayMs) {
        public static Reply json(int status, String body) {
            return new Reply(status, body, 0);
        }

        public static Reply slow(long delayMs) {
            return new Reply(200, "{\"success\":true}", delayMs);
        }
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Deque<Reply>> scripts = new ConcurrentHashMap<>();

    public StubHiringApi() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(executor);   // a slow answer must not hold up the next request
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hiring";
    }

    public String webhookUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + WEBHOOK_PATH;
    }

    /** The registration answer that points the app at this server's webhook. */
    public String registration() {
        return "{\"webhook\":\"" + webhookUrl() + "\",\"accessToken\":\"" + TOKEN + "\"}";
    }

    /** Queue answers for a path; the last one is repeated once the queue runs down to it. */
    public StubHiringApi on(String path, Reply... replies) {
        scripts.put(path, new ArrayDeque<>(List.of(replies)));
        return this;
    }

    public List<Recorded> requests() {
        return List.copyOf(requests);
    }

    public List<Recorded> requestsTo(String path) {
        return requests.stream().filter(r -> r.path().equals(path)).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            requests.add(new Recorded(exchange.getRequestMethod(), path,
                    Map.copyOf(exchange.getRequestHeaders()), body));

            Reply reply = next(path);
            if (reply.delayMs() > 0) {
                try {
                    Thread.sleep(reply.delayMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } catch (IOException ignored) {
            // the client gave up (read timeout); nothing left to answer
        }
    }

    private Reply next(String path) {
        Deque<Reply> script = scripts.get(path);
        if (script == null || script.isEmpty()) {
            return Reply.json(404, "{\"error\":\"no route\"}");
        }
        synchronized (script) {
            return script.size() > 1 ? script.poll() : script.peek();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
