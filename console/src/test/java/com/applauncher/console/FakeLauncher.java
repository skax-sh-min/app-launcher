package com.applauncher.console;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 시험용 런처 관리 API — 경로마다 정해 둔 JSON 을 돌려주고, 받은 요청을 적어 둔다. */
final class FakeLauncher implements AutoCloseable {

    static final String TOKEN = "t".repeat(64);

    record Seen(String method, String path, String auth, String actor, String ifMatch, String body) {
    }

    record Answer(int status, String json) {
    }

    final Path home;
    private final HttpServer server;
    final Map<String, Answer> answers = new ConcurrentHashMap<>();
    final List<Seen> seen = new CopyOnWriteArrayList<>();

    FakeLauncher(Path home) throws IOException {
        this.home = home;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        server.createContext("/", this::handle);
        server.start();
        Files.writeString(home.resolve("launcher.properties"), "api.bind=127.0.0.1   # loopback\napi.port=" + port() + "\n");
        Files.writeString(home.resolve("launcher.token"), TOKEN + "\n");
    }

    int port() {
        return server.getAddress().getPort();
    }

    FakeLauncher answer(String methodAndPath, int status, String json) {
        answers.put(methodAndPath, new Answer(status, json));
        return this;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String key = ex.getRequestMethod() + " " + ex.getRequestURI();
            seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), ex.getRequestHeaders().getFirst("Authorization"),
                    ex.getRequestHeaders().getFirst("X-Launcher-Actor"), ex.getRequestHeaders().getFirst("If-Match"),
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Answer a = answers.getOrDefault(key, new Answer(404, "{\"code\":\"not-found\",\"message\":\"no " + key + "\"}"));
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                a = new Answer(401, "{\"code\":\"unauthorized\",\"message\":\"bad token\"}");
            }
            byte[] b = a.json().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(a.status(), b.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(b);
            }
        }
    }

    void stop() {
        server.stop(0);
    }

    @Override
    public void close() {
        stop();
    }
}
