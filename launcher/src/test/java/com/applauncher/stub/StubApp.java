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
import java.nio.file.StandardCopyOption;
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
 * STUB_BROKEN_VERSIONS   쉼표 목록 — 자기 버전이 있으면 STUB_DB 에 "broken" 을 쓰고 코드 3 으로 바로 끝난다
 * STUB_DB                /prepare 가 백업하는 파일
 * STUB_MARKER            기동할 때마다 "started &lt;version&gt; &lt;pid&gt;" 를 덧붙인다
 * </pre>
 * 경로: {@code GET /health}, {@code POST /shutdown}(X-Launcher-Token = LAUNCHER_APP_TOKEN 일 때만), {@code POST /prepare}
 * ({@code dbBackup=<경로>} 출력), {@code GET /env}(LAUNCHER_* 를 key=value 로).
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
            String db = System.getenv("STUB_DB");
            if (db != null) Files.writeString(Path.of(db), "broken by " + version);
            System.out.println("version " + version + " is broken");
            System.exit(3);
        }
        long healthyAfter = Long.parseLong(env("STUB_HEALTHY_AFTER_MS", "0"));
        String unhealthyFile = System.getenv("STUB_UNHEALTHY_FILE");
        String portText = System.getenv("STUB_PORT");
        if (portText != null) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(portText)), 16);
            server.createContext("/health", ex -> {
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
            server.createContext("/prepare", ex -> {
                String db = System.getenv("STUB_DB");
                if (db == null || !Files.exists(Path.of(db))) {
                    reply(ex, 200, "dbBackup=");
                    return;
                }
                Path backup = Path.of(db + ".pre-update");
                Files.copy(Path.of(db), backup, StandardCopyOption.REPLACE_EXISTING);
                reply(ex, 200, "note: backed up\ndbBackup=" + backup.toString().replace('\\', '/') + "\n");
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
        System.out.println("stub " + version + " up (pid " + ProcessHandle.current().pid() + ")");
        String exitAfter = System.getenv("STUB_EXIT_AFTER_MS");
        if (exitAfter != null) {
            Thread.sleep(Long.parseLong(exitAfter));
            System.exit(Integer.parseInt(env("STUB_EXIT_CODE", "1")));
        }
        Thread.currentThread().join();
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
