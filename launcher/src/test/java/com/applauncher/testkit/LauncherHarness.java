package com.applauncher.testkit;

import static org.junit.jupiter.api.Assertions.fail;

import com.applauncher.LauncherService;
import com.applauncher.util.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/** 시나리오 테스트 — 임시 런처 home 에 진짜 {@link LauncherService} 를 띄우고 관리 API 로 다룬다. */
public final class LauncherHarness implements AutoCloseable {

    public record Res(int status, Map<String, Object> body) {
        public String str(String k) {
            Object v = body.get(k);
            return v == null ? null : v.toString();
        }
    }

    public final Path home;
    private final Map<String, String> launcherProps = new LinkedHashMap<>();
    private final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private LauncherService svc;

    public LauncherHarness(Path home) {
        this.home = home;
        launcherProps.put("api.port", "0");
        launcherProps.put("tick", "50ms");
        launcherProps.put("on-shutdown", "stop-apps");
    }

    public LauncherHarness launcher(String key, String value) {
        launcherProps.put(key, value);
        return this;
    }

    /** {@code apps/<id>.properties} 를 쓴다. {@code home} 은 기본 {@code apps-home/<id>}. */
    public Path app(String id, String... keyValues) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("home", "apps-home/" + id);
        m.put("shutdown.timeout", "5s");
        m.put("restart.delay", "100ms");
        for (int i = 0; i + 1 < keyValues.length; i += 2) m.put(keyValues[i], keyValues[i + 1]);
        StringBuilder sb = new StringBuilder();
        m.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        Files.createDirectories(home.resolve("apps"));
        Files.writeString(home.resolve("apps/" + id + ".properties"), sb.toString());
        Path appHome = home.resolve(m.get("home")).normalize();
        Files.createDirectories(appHome);
        return appHome;
    }

    public LauncherHarness start() throws IOException {
        StringBuilder sb = new StringBuilder();
        launcherProps.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        Files.writeString(home.resolve("launcher.properties"), sb.toString());
        svc = new LauncherService(home, new PrintStream(console, true, StandardCharsets.UTF_8));
        svc.start();
        return this;
    }

    /** 런처만 멈춘다(앱은 {@code on-shutdown} 대로). */
    public void stopLauncher() {
        if (svc != null) svc.stop();
        svc = null;
    }

    public String consoleText() {
        return console.toString(StandardCharsets.UTF_8);
    }

    public String adminToken() throws IOException {
        return Files.readString(home.resolve("launcher.token")).strip();
    }

    public Res get(String path) throws Exception {
        return call("GET", path, adminToken());
    }

    public Res post(String path) throws Exception {
        return call("POST", path, adminToken());
    }

    @SuppressWarnings("unchecked")
    public Res call(String method, String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + svc.port() + path))
                .timeout(Duration.ofSeconds(60)).method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) b.header("Authorization", "Bearer " + token);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Object body = Json.parse(r.body());
        return new Res(r.statusCode(), body instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", body));
    }

    /** 관리자 토큰으로 JSON 본문을 보낸다 — 헤더는 이름·값을 번갈아 준다. */
    @SuppressWarnings("unchecked")
    public Res send(String method, String path, String json, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + svc.port() + path))
                .timeout(Duration.ofSeconds(60)).method(method, HttpRequest.BodyPublishers.ofString(json))
                .header("Authorization", "Bearer " + adminToken()).header("Content-Type", "application/json");
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Object body = Json.parse(r.body());
        return new Res(r.statusCode(), body instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", body));
    }

    /** 주어진 토큰(null 이면 없음)으로 JSON 본문을 보낸다 — 앱이 보내는 요청. */
    @SuppressWarnings("unchecked")
    public Res sendAs(String token, String method, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + svc.port() + path))
                .timeout(Duration.ofSeconds(60)).method(method, HttpRequest.BodyPublishers.ofString(json))
                .header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Object body = Json.parse(r.body());
        return new Res(r.statusCode(), body instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", body));
    }

    public int port() {
        return svc.port();
    }

    /**
     * 토큰 없이 JSON 을 보낸다 — 자동 등록 요청. 소켓을 직접 열어 보내는 쪽 주소({@code from}, 예: 127.0.0.2)를 고를 수 있다. 헤더는 이름·값을
     * 번갈아 준다({@code Content-Type} 을 주지 않으면 application/json).
     */
    @SuppressWarnings("unchecked")
    public Res rawPost(String from, String path, String json, String... headers) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
                + "Content-Length: " + body.length + "\r\n");
        boolean type = false;
        for (int i = 0; i + 1 < headers.length; i += 2) {
            head.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
            type |= headers[i].equalsIgnoreCase("Content-Type");
        }
        if (!type) head.append("Content-Type: application/json\r\n");
        head.append("\r\n");
        try (java.net.Socket s = new java.net.Socket(java.net.InetAddress.getByName("127.0.0.1"), svc.port(),
                java.net.InetAddress.getByName(from), 0)) {
            s.setSoTimeout(60_000);
            s.getOutputStream().write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().write(body);
            s.getOutputStream().flush();
            String all = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int status = Integer.parseInt(all.substring(9, 12));
            String text = all.substring(all.indexOf("\r\n\r\n") + 4);
            Object parsed = text.isBlank() ? Map.of() : Json.parse(text);
            return new Res(status, parsed instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", parsed));
        }
    }

    public Map<String, Object> app(String id) throws Exception {
        return get("/apps/" + id).body();
    }

    public String state(String id) throws Exception {
        return String.valueOf(app(id).get("state"));
    }

    /** 조건이 맞을 때까지 앱 상세를 다시 읽는다. */
    public Map<String, Object> await(String id, Predicate<Map<String, Object>> cond, Duration limit, String what) throws Exception {
        Instant deadline = Instant.now().plus(limit);
        Map<String, Object> last = null;
        while (Instant.now().isBefore(deadline)) {
            last = app(id);
            if (cond.test(last)) return last;
            Thread.sleep(50);
        }
        fail("timed out waiting for " + id + " " + what + "; last=" + last + "\n--- launcher log ---\n" + consoleText());
        return last;
    }

    public Map<String, Object> awaitState(String id, String state, Duration limit) throws Exception {
        return await(id, m -> state.equals(m.get("state")), limit, "to be " + state);
    }

    public static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Override
    public void close() {
        try {
            if (svc != null) svc.stop();
        } finally {
            killLeftovers();
        }
    }

    /** 테스트가 실패해도 가짜 앱이 남지 않게 — 상태 파일의 pid 를 강제 종료한다. */
    private void killLeftovers() {
        Path appsHome = home.resolve("apps-home");
        if (!Files.isDirectory(appsHome)) return;
        try (var dirs = Files.list(appsHome)) {
            dirs.forEach(d -> {
                Path st = d.resolve(".launcher/state.properties");
                try {
                    if (!Files.isRegularFile(st)) return;
                    for (String line : Files.readAllLines(st)) {
                        if (line.startsWith("pid=") && line.length() > 4) {
                            ProcessHandle.of(Long.parseLong(line.substring(4).strip())).ifPresent(ProcessHandle::destroyForcibly);
                        }
                    }
                } catch (IOException | NumberFormatException ignored) {
                    // 정리일 뿐
                }
            });
        } catch (IOException ignored) {
            // 정리일 뿐
        }
    }
}
