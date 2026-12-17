package com.applauncher.console.launcher;

import com.applauncher.console.ConsoleProperties;
import com.applauncher.console.launcher.Models.AppDetail;
import com.applauncher.console.launcher.Models.AppList;
import com.applauncher.console.launcher.Models.AppSummary;
import com.applauncher.console.launcher.Models.LauncherInfo;
import com.applauncher.console.launcher.Models.LogView;
import java.io.IOException;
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
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 런처 관리 API(§9.1) 클라이언트 — JDK {@link HttpClient}, 관리자 토큰. DESIGN §9.7 "콘솔 내부 구조".
 *
 * <ul>
 *   <li>주소는 {@code launcher.properties} 의 {@code api.bind}·{@code api.port}({@code 0.0.0.0} 이면 {@code 127.0.0.1}).</li>
 *   <li>토큰은 {@code launcher.token} 에서 읽고, 401 이면 한 번 다시 읽는다(런처가 새로 만들었을 수 있다). 토큰은 이 객체 밖으로 나가지 않는다 —
 *       템플릿·응답·로그에 싣지 않는다.</li>
 *   <li>연결·읽기 3초(업데이트 확인 35초, 적용 40초 — §9.5 의 {@code LauncherClient} 와 같은 값).</li>
 *   <li>{@code GET /apps} 2초 · {@code GET /launcher} 10초를 모든 세션이 함께 쓴다 — 브라우저 수만큼 런처 호출이 늘지 않게. 마지막으로 받은
 *       목록은 런처에 닿지 못할 때 화면이 "마지막 정보"로 보인다.</li>
 * </ul>
 */
@Component
public class LauncherApi {

    private static final Logger log = LoggerFactory.getLogger(LauncherApi.class);
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    public static final Duration CHECK_TIMEOUT = Duration.ofSeconds(35);
    public static final Duration APPLY_TIMEOUT = Duration.ofSeconds(40);
    static final Duration APPS_TTL = Duration.ofSeconds(2);
    static final Duration LAUNCHER_TTL = Duration.ofSeconds(10);

    private final Path home;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String baseUrl;
    private final Path tokenFile;
    private volatile String token;

    private final Object appsLock = new Object();
    private volatile Stamped<List<AppSummary>> apps;
    private final Object launcherLock = new Object();
    private volatile Stamped<LauncherInfo> launcher;
    private volatile Instant lastProblemLogged = Instant.EPOCH;

    /** 받은 값과 받은 시각. */
    public record Stamped<T>(T value, Instant at) {
    }

    /** 수명주기 동작의 결과 — 런처의 상태 코드와 본문. */
    public record Reply(int status, Map<String, Object> body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }

        public String code() {
            Object c = body.get("code");
            return c == null ? "" : c.toString();
        }

        public String message() {
            Object m = body.get("message");
            return m == null ? "" : m.toString();
        }
    }

    public LauncherApi(ConsoleProperties props, JsonMapper json) {
        this.json = json;
        if (props.getLauncherHome() == null) {
            throw new IllegalStateException("console.launcher-home (CONSOLE_LAUNCHER_HOME) is required - the launcher's home folder");
        }
        this.home = props.getLauncherHome().toAbsolutePath().normalize();
        if (!Files.isDirectory(home)) throw new IllegalStateException("console.launcher-home is not a folder: " + home);
        Map<String, String> lp = readLauncherProperties(home.resolve("launcher.properties"));
        this.baseUrl = apiUrl(lp.getOrDefault("api.bind", "127.0.0.1"), lp.getOrDefault("api.port", "7070"));
        this.tokenFile = home.resolve(lp.getOrDefault("api.token-file", "launcher.token")).normalize();
        log.info("launcher admin API: {} (token from {})", baseUrl, tokenFile);
    }

    // ═════════════════════════ 읽기 ═════════════════════════

    /** {@code GET /launcher} — 10초 동안 함께 쓴다. */
    public LauncherInfo launcher() {
        Stamped<LauncherInfo> c = launcher;
        if (c != null && fresh(c, LAUNCHER_TTL)) return c.value();
        synchronized (launcherLock) {
            c = launcher;
            if (c != null && fresh(c, LAUNCHER_TTL)) return c.value();
            LauncherInfo v = read(send("GET", "/launcher", TIMEOUT, null), LauncherInfo.class);
            launcher = new Stamped<>(v, Instant.now());
            return v;
        }
    }

    /** {@code GET /apps} — 2초 동안 함께 쓴다. */
    public Stamped<List<AppSummary>> apps() {
        Stamped<List<AppSummary>> c = apps;
        if (c != null && fresh(c, APPS_TTL)) return c;
        synchronized (appsLock) {
            c = apps;
            if (c != null && fresh(c, APPS_TTL)) return c;
            AppList v = read(send("GET", "/apps", TIMEOUT, null), AppList.class);
            Stamped<List<AppSummary>> s = new Stamped<>(v.apps() == null ? List.of() : List.copyOf(v.apps()), Instant.now());
            apps = s;
            return s;
        }
    }

    /** 마지막으로 받은 앱 목록 — 런처에 닿지 못할 때 보인다. 없으면 null. */
    public Stamped<List<AppSummary>> lastApps() {
        return apps;
    }

    public AppDetail app(String id) {
        return read(send("GET", "/apps/" + id, TIMEOUT, null), AppDetail.class);
    }

    public Models.UpdateInfo update(String id) {
        return read(send("GET", "/apps/" + id + "/update", TIMEOUT, null), Models.UpdateInfo.class);
    }

    /** 승인할 내용 — 원격 앱이면 런처가 409 {@code remote-app}. */
    public Models.Approval approval(String id) {
        return read(send("GET", "/apps/" + id + "/approve", TIMEOUT, null), Models.ApprovalReply.class).app();
    }

    public LogView logs(String id, int tail) {
        return read(send("GET", "/apps/" + id + "/logs?tail=" + tail, TIMEOUT, null), LogView.class);
    }

    // ═════════════════════════ 동작 ═════════════════════════

    /**
     * 상태를 바꾸는 요청 — 런처의 응답을 그대로 돌려준다(거절도). 닿지 못하면 {@link LauncherException}. 끝나면 목록 캐시를 버린다.
     *
     * @param actor 런처 로그에 남길 접속 주소({@code X-Launcher-Actor})
     */
    public Reply post(String path, Duration timeout, String actor) {
        try {
            return send("POST", path, timeout, actor);
        } finally {
            apps = null;
        }
    }

    // ═════════════════════════ 설정 API (§9.7 "런처 쪽") ═════════════════════════

    /** {@code GET /apps/{id}/config} — 파일 원문, {@code etag}, 키마다 값·적용 값·출처. */
    public Models.ConfigView config(String id) {
        return read(send("GET", "/apps/" + id + "/config", TIMEOUT, null), Models.ConfigView.class);
    }

    /**
     * {@code PUT /apps/{id}/config} — 런처의 응답을 그대로 돌려준다({@code 400 invalid-config} 의 {@code errors}, {@code 409 config-changed} 의
     * {@code etag} 등). 저장하면 목록 캐시를 버린다.
     *
     * @param etag   화면을 그릴 때 읽은 {@code etag} — 그 사이 파일이 바뀌었으면 런처가 409
     * @param dryRun true 면 검사만
     */
    public Reply putConfig(String id, String etag, Map<String, String> set, java.util.Collection<String> remove, boolean dryRun,
                           String actor) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("set", set);
        body.put("remove", List.copyOf(remove));
        try {
            return send("PUT", "/apps/" + id + "/config" + (dryRun ? "?dryRun=true" : ""), Duration.ofSeconds(35), actor,
                    json.writeValueAsString(body), Map.of("If-Match", etag));
        } finally {
            if (!dryRun) {
                apps = null;
                launcher = null;
            }
        }
    }

    // ═════════════════════════ 내부 ═════════════════════════

    private Reply send(String method, String path, Duration timeout, String actor) {
        return send(method, path, timeout, actor, null, Map.of());
    }

    /** @param jsonBody 본문(JSON) — null 이면 본문 없음 */
    private Reply send(String method, String path, Duration timeout, String actor, String jsonBody, Map<String, String> headers) {
        for (int attempt = 1; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                    .method(method, jsonBody == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .header("Authorization", "Bearer " + token(attempt > 1))
                    .header("Accept", "application/json");
            if (jsonBody != null) b.header("Content-Type", "application/json");
            headers.forEach(b::header);
            if (actor != null) b.header("X-Launcher-Actor", actor);
            HttpResponse<String> r;
            try {
                r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw unreachable(method + " " + path + ": " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw LauncherException.unreachable("interrupted");
            }
            if (r.statusCode() == 401 && attempt == 1) continue;     // 토큰이 바뀌었을 수 있다
            return new Reply(r.statusCode(), body(r.body()));
        }
    }

    private <T> T read(Reply r, Class<T> type) {
        if (!r.ok()) throw new LauncherException(r.status(), r.code(), r.message());
        return json.convertValue(r.body(), type);
    }

    private Map<String, Object> body(String text) {
        if (text == null || text.isBlank()) return Map.of();
        try {
            Object o = json.readValue(text, Object.class);
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (JacksonException e) {
            // 아래
        }
        return Map.of("code", "bad-response", "message", "the launcher sent a response that is not JSON");
    }

    private String token(boolean reload) {
        String t = token;
        if (t != null && !reload) return t;
        try {
            t = Files.readString(tokenFile, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw unreachable("cannot read the launcher token " + tokenFile + ": " + e.getMessage());
        }
        token = t;
        return t;
    }

    private LauncherException unreachable(String why) {
        // 폴링마다 실패하므로 로그는 분에 한 번
        Instant now = Instant.now();
        if (Duration.between(lastProblemLogged, now).toSeconds() >= 60) {
            lastProblemLogged = now;
            log.warn("cannot reach the launcher at {}: {}", baseUrl, why);
        }
        return LauncherException.unreachable(why);
    }

    private static boolean fresh(Stamped<?> s, Duration ttl) {
        return Duration.between(s.at(), Instant.now()).compareTo(ttl) < 0;
    }

    /** 관리 API 주소 — 모든 주소에서 받는 bind 는 루프백으로, IPv6 는 대괄호로(런처의 {@code localApiUrl} 과 같다). */
    static String apiUrl(String bind, String port) {
        String b = bind.strip();
        if (b.startsWith("[") && b.endsWith("]")) b = b.substring(1, b.length() - 1);
        String host = b.equals("0.0.0.0") || b.equals("::") || b.isEmpty() ? "127.0.0.1" : b;
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port.strip();
    }

    /** {@code launcher.properties} — 런처와 같은 규칙(값 뒤 주석은 공백 + {@code #}). 없으면 빈 맵(기본값). */
    static Map<String, String> readLauncherProperties(Path file) {
        Map<String, String> m = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return m;
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + file + ": " + e.getMessage(), e);
        }
        for (String raw : lines) {
            String t = raw.strip();
            if (t.startsWith("﻿")) t = t.substring(1);
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String v = t.substring(eq + 1);
            for (int i = 1; i < v.length(); i++) {
                if (v.charAt(i) == '#' && Character.isWhitespace(v.charAt(i - 1))) {
                    v = v.substring(0, i);
                    break;
                }
            }
            m.put(t.substring(0, eq).strip(), v.strip());
        }
        return m;
    }
}
