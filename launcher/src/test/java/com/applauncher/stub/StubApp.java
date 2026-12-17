package com.applauncher.stub;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Properties;

/**
 * 시나리오 테스트의 가짜 앱 — 환경변수로 행동을 정한다. JDK 만 쓴다(런처가 이 클래스만 담은 jar 를 띄운다).
 *
 * <pre>
 * STUB_PORT              HTTP 포트 (없으면 HTTP 없음)
 * STUB_HEALTHY_AFTER_MS  기동 후 이만큼 지나야 /health 가 200
 * STUB_EXIT_AFTER_MS     이만큼 뒤 STUB_EXIT_CODE(기본 1)로 끝난다
 * STUB_UNHEALTHY_FILE    이 파일이 있으면 /health 가 503
 * STUB_SLOW_HEALTH_FILE  이 파일이 있으면 /health 가 그 안의 밀리초만큼 기다렸다 답한다
 * STUB_BROKEN_VERSIONS   쉼표 목록 — 자기 버전이 있으면 데이터를 망가뜨리고(STUB_DATA_DIR) 코드 3 으로 바로 끝난다
 * STUB_DATA_DIR          망가뜨릴 데이터 폴더: app.db 덮어쓰기 · app.db-wal 만들기 · new.txt 만들기 · old.txt 지우기
 * STUB_BUSY_FILE         이 파일이 있으면 /stop-check 가 ready:false (사유 = 파일 내용)
 * STUB_MARKER            기동할 때마다 "started &lt;version&gt; &lt;pid&gt;" 를 덧붙인다
 * STUB_ANNOUNCE_STOP     1 이면 끝날 때(종료 hook) 런처에 종료 예고를 보낸다 — LAUNCHER_LIFECYCLE_URL(없으면 LAUNCHER_API_URL)로
 * </pre>
 * 경로: {@code GET /health}, {@code POST /shutdown} · {@code GET /stop-check}(X-Launcher-Token = LAUNCHER_APP_TOKEN 일 때만),
 * {@code GET /env}(LAUNCHER_* 를 key=value 로), {@code POST /quit?code=N}(스스로 끝난다 — 종료 hook 이 돈다).
 */
public final class StubApp {

    public static void main(String[] args) throws Exception {
        String version = version();
        long started = System.currentTimeMillis();
        String marker = System.getenv("STUB_MARKER");
        if (marker != null) {
            Files.writeString(Path.of(marker), "started " + version + " " + ProcessHandle.current().pid() + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        String broken = env("STUB_BROKEN_VERSIONS", "");
        if (Arrays.asList(broken.split(",")).contains(version)) {
            String data = System.getenv("STUB_DATA_DIR");
            if (data != null) {
                Path d = Path.of(data);
                Files.writeString(d.resolve("app.db"), "broken by " + version);
                Files.writeString(d.resolve("app.db-wal"), "wal of " + version);
                Files.writeString(d.resolve("new.txt"), "made by " + version);
                Files.deleteIfExists(d.resolve("old.txt"));
            }
            System.out.println("version " + version + " is broken");
            System.exit(3);
        }
        long healthyAfter = Long.parseLong(env("STUB_HEALTHY_AFTER_MS", "0"));
        String unhealthyFile = System.getenv("STUB_UNHEALTHY_FILE");
        String slowHealthFile = System.getenv("STUB_SLOW_HEALTH_FILE");
        String portText = System.getenv("STUB_PORT");
        if (portText != null) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(portText)), 16);
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());   // 느린 /health 가 다른 요청을 막지 않게
            server.createContext("/health", ex -> {
                if (slowHealthFile != null && Files.exists(Path.of(slowHealthFile))) {
                    try {
                        Thread.sleep(Long.parseLong(Files.readString(Path.of(slowHealthFile)).strip()));
                    } catch (InterruptedException | NumberFormatException ignored) {
                        // 그냥 답한다
                    }
                }
                boolean ok = System.currentTimeMillis() - started >= healthyAfter
                        && (unhealthyFile == null || !Files.exists(Path.of(unhealthyFile)));
                reply(ex, ok ? 200 : 503, ok ? "ok " + version : "not yet");
            });
            server.createContext("/shutdown", ex -> {
                String want = System.getenv("LAUNCHER_APP_TOKEN");
                String got = ex.getRequestHeaders().getFirst("X-Launcher-Token");
                if (want == null || !want.equals(got)) {
                    reply(ex, 403, "bad token");
                    return;
                }
                reply(ex, 200, "bye");
                new Thread(() -> {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                        // 끝낸다
                    }
                    System.exit(0);
                }).start();
            });
            server.createContext("/stop-check", ex -> {
                String want = System.getenv("LAUNCHER_APP_TOKEN");
                String got = ex.getRequestHeaders().getFirst("X-Launcher-Token");
                if (want == null || !want.equals(got)) {
                    reply(ex, 403, "bad token");
                    return;
                }
                String busy = System.getenv("STUB_BUSY_FILE");
                if (busy != null && Files.exists(Path.of(busy))) {
                    String why = Files.readString(Path.of(busy)).strip().replace("\"", "'");
                    reply(ex, 200, "{\"ready\":false,\"reason\":\"" + why + "\"}");
                } else {
                    reply(ex, 200, "{\"ready\":true}");
                }
            });
            server.createContext("/quit", ex -> {
                String q = ex.getRequestURI().getQuery();
                int code = q != null && q.startsWith("code=") ? Integer.parseInt(q.substring(5)) : 0;
                reply(ex, 200, "quitting " + code);
                new Thread(() -> {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                        // 끝낸다
                    }
                    System.exit(code);
                }).start();
            });
            server.createContext("/env", ex -> {
                StringBuilder sb = new StringBuilder();
                System.getenv().forEach((k, v) -> {
                    if (k.startsWith("LAUNCHER_")) sb.append(k).append('=').append(v).append('\n');
                });
                reply(ex, 200, sb.toString());
            });
            server.start();
        }
        if ("1".equals(System.getenv("STUB_ANNOUNCE_STOP"))) Runtime.getRuntime().addShutdownHook(new Thread(StubApp::announceStop));
        System.out.println("stub " + version + " up (pid " + ProcessHandle.current().pid() + ")");
        String exitAfter = System.getenv("STUB_EXIT_AFTER_MS");
        if (exitAfter != null) {
            Thread.sleep(Long.parseLong(exitAfter));
            System.exit(Integer.parseInt(env("STUB_EXIT_CODE", "1")));
        }
        Thread.currentThread().join();
    }

    /** 런처에 종료 예고 — 연동 라이브러리가 하는 것과 같은 요청. 실패는 무시한다. */
    private static void announceStop() {
        String base = env("LAUNCHER_LIFECYCLE_URL", env("LAUNCHER_API_URL", ""));
        String token = System.getenv("LAUNCHER_APP_TOKEN");
        String id = System.getenv("LAUNCHER_APP_ID");
        if (base.isEmpty() || token == null || id == null) return;
        try {
            java.net.http.HttpClient c = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(1)).build();
            String body = "{\"event\":\"stopping\",\"pid\":" + ProcessHandle.current().pid() + ",\"reason\":\"stub-quit\"}";
            var r = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/apps/" + id + "/lifecycle"))
                    .timeout(java.time.Duration.ofSeconds(2)).header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            System.out.println("announced stop: " + r.statusCode() + " " + r.body());
        } catch (Exception e) {
            System.out.println("could not announce stop: " + e);
        }
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    private static String version() throws IOException {
        try (InputStream in = StubApp.class.getResourceAsStream("/META-INF/build-info.properties")) {
            if (in == null) return "unknown";
            Properties p = new Properties();
            p.load(in);
            return p.getProperty("build.version", "unknown");
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
