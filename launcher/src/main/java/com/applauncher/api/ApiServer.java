package com.applauncher.api;

import com.applauncher.config.AppConfig;
import com.applauncher.config.LauncherSettings;
import com.applauncher.supervisor.AppManager;
import com.applauncher.supervisor.OpResult;
import com.applauncher.util.Durations;
import com.applauncher.util.Json;
import com.applauncher.util.Log;
import com.applauncher.util.Tokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 로컬 관리 API — DESIGN §9.1 · §9.3. JDK {@code com.sun.net.httpserver} 위에, 모든 요청에 {@code Authorization: Bearer <토큰>}.
 *
 * <ul>
 *   <li>관리자 토큰({@code launcher.token}) — 모든 경로.</li>
 *   <li>앱 범위 토큰({@code <앱 home>/.launcher/app.token}) — 자기 앱의 {@code /apps/{id}/update}, {@code POST /apps/{id}/restart},
 *       {@code POST /apps/{id}/lifecycle/cancel} 만. check·apply·restart 는 앱 설정의
 *       {@code app-api.allow-check}/{@code allow-apply}/{@code allow-restart} 가 켜져 있어야 한다.</li>
 * </ul>
 */
public final class ApiServer {

    private final AppManager manager;
    private final String adminToken;
    private final String version;
    private final Instant startedAt = Instant.now();
    private HttpServer server;

    public ApiServer(AppManager manager, String adminToken, String version) {
        this.manager = manager;
        this.adminToken = adminToken;
        this.version = version;
    }

    public int start(String bind, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(bind, port), 32);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(1);
    }

    private enum Caller { ADMIN, APP, NONE }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            Map<String, String> query = query(ex.getRequestURI().getRawQuery());
            List<String> seg = new ArrayList<>(Arrays.asList(path.replaceAll("^/+|/+$", "").split("/")));
            if (seg.size() == 1 && seg.get(0).isEmpty()) seg.clear();
            String token = bearer(ex);
            if (seg.size() == 1 && seg.get(0).equals("register")) {
                register(ex, method);          // 토큰이 없는 앱의 자동 등록 — 인증 대신 자기 규칙(DESIGN §9.6)
                return;
            }
            String appId = seg.size() >= 2 && seg.get(0).equals("apps") ? seg.get(1) : null;
            if (seg.size() == 3 && appId != null && seg.get(2).equals("lifecycle")) {
                lifecycle(ex, method, appId, token);   // 앱 자신의 알림 — 그 앱의 토큰만(DESIGN §9.8)
                return;
            }
            Caller caller = Tokens.equal(adminToken, token) ? Caller.ADMIN
                    : appId != null && manager.appTokenValid(appId, token) ? Caller.APP : Caller.NONE;
            if (caller == Caller.NONE) {
                send(ex, 401, Map.of("code", "unauthorized", "message", "missing or wrong bearer token"));
                return;
            }
            route(ex, method, seg, query, caller);
        } catch (RuntimeException e) {
            // 예외 내용(경로·내부 상태)은 응답에 싣지 않고 로그에만 남긴다 — 응답에는 로그에서 찾을 참조 번호만
            String ref = Long.toHexString(System.nanoTime() & 0xffffffL);
            StackTraceElement[] st = e.getStackTrace();
            Log.error(null, "api error [" + ref + "] " + ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + ": " + e
                    + (st.length > 0 ? " at " + st[0] : ""));
            try {
                send(ex, 500, Map.of("code", "internal", "message", "internal error - see the launcher log (ref " + ref + ")"));
            } catch (IOException ignored) {
                // 연결이 이미 닫혔다
            }
        }
    }

    private void route(HttpExchange ex, String method, List<String> seg, Map<String, String> q, Caller caller) throws IOException {
        // 앱 토큰은 /apps/{own}/update, POST /apps/{own}/restart, 자기 restart 대기 취소만
        boolean updatePath = seg.size() >= 3 && seg.get(0).equals("apps") && seg.get(2).equals("update");
        boolean restartPath = seg.size() == 3 && seg.get(0).equals("apps") && seg.get(2).equals("restart") && method.equals("POST");
        boolean lifecycleCancelPath = seg.size() == 4 && seg.get(0).equals("apps") && seg.get(2).equals("lifecycle")
                && seg.get(3).equals("cancel") && method.equals("POST");
        if (caller == Caller.APP && !updatePath && !restartPath && !lifecycleCancelPath) {
            send(ex, 403, Map.of("code", "forbidden",
                    "message", "an app token may only use /apps/{its id}/update, /restart, and /lifecycle/cancel"));
            return;
        }
        // 다른 PC 의 원격 앱 토큰은 조회 전용 — 내부망을 평문으로 지나는 토큰이다(DESIGN §9.6)
        if (caller == Caller.APP && manager.config(seg.get(1)).map(AppConfig::remote).orElse(false)
                && !(method.equals("GET") && seg.size() == 3 && updatePath)) {
            send(ex, 403, Map.of("code", "forbidden", "message", "an app on another PC may only read /apps/{its id}/update"));
            return;
        }
        String key = method + " /" + String.join("/", seg.stream().map(s -> s.isEmpty() ? s : "*").toList());
        String id = seg.size() >= 2 ? seg.get(1) : null;
        switch (seg.size()) {
            case 1 -> {
                if (method.equals("GET") && seg.get(0).equals("launcher")) {
                    send(ex, 200, launcherInfo());
                    return;
                }
                if (method.equals("GET") && seg.get(0).equals("apps")) {
                    send(ex, 200, Map.of("apps", manager.list()));
                    return;
                }
            }
            case 2 -> {
                if (seg.get(0).equals("apps") && method.equals("POST") && id.equals("start-all")) {
                    op(ex, manager::startAllApps);
                    return;
                }
                if (seg.get(0).equals("apps") && method.equals("POST") && id.equals("stop-all")) {
                    op(ex, () -> manager.stopAllApps("true".equals(q.get("force"))));
                    return;
                }
                if (seg.get(0).equals("apps") && method.equals("GET")) {
                    Optional<Map<String, Object>> d = manager.detail(id);
                    if (d.isEmpty()) send(ex, 404, Map.of("code", "unknown-app", "message", "no app named " + id));
                    else send(ex, 200, d.get());
                    return;
                }
            }
            case 3 -> {
                if (seg.get(0).equals("apps") && method.equals("POST")) {
                    switch (seg.get(2)) {
                        case "start" -> {
                            op(ex, () -> manager.start(id));
                            return;
                        }
                        case "stop" -> {
                            boolean force = "true".equals(q.get("force"));
                            if (force && caller == Caller.APP) {
                                send(ex, 400, Map.of("code", "force-not-allowed",
                                        "message", "an app token cannot skip stop-check (force) - only the admin token can"));
                                return;
                            }
                            op(ex, () -> manager.stop(id, "true".equals(q.get("cascade")), force));
                            return;
                        }
                        case "restart" -> {
                            boolean force = "true".equals(q.get("force"));
                            if (force && caller == Caller.APP) {
                                send(ex, 400, Map.of("code", "force-not-allowed",
                                        "message", "an app token cannot skip stop-check (force) - only the admin token can"));
                                return;
                            }
                            if (caller == Caller.APP) {
                                if (!manager.config(id).map(c -> c.appApi().allowRestart()).orElse(false)) {
                                    send(ex, 403, Map.of("code", "forbidden", "message", "app-api.allow-restart is off"));
                                    return;
                                }
                                op(ex, () -> manager.restartByApp(id));
                            } else {
                                op(ex, () -> manager.restart(id, force));
                            }
                            return;
                        }
                        case "rotate-app-token" -> {
                            op(ex, () -> manager.rotateAppToken(id));
                            return;
                        }
                        case "approve" -> {
                            op(ex, () -> manager.approve(id));
                            return;
                        }
                        default -> {
                        }
                    }
                }
                if (seg.get(0).equals("apps") && method.equals("GET") && seg.get(2).equals("update")) {
                    Optional<Map<String, Object>> u = manager.updateStatus(id);
                    if (u.isEmpty()) send(ex, 404, Map.of("code", "unknown-app", "message", "no app named " + id));
                    else send(ex, 200, u.get());
                    return;
                }
                if (seg.get(0).equals("apps") && method.equals("GET") && seg.get(2).equals("approve")) {
                    op(ex, () -> manager.approvalInfo(id));
                    return;
                }
                if (seg.get(0).equals("apps") && method.equals("GET") && seg.get(2).equals("logs")) {
                    logs(ex, id, q);
                    return;
                }
                if (seg.get(0).equals("apps") && seg.get(2).equals("config")) {
                    if (method.equals("GET")) {
                        op(ex, () -> manager.configView(id));
                        return;
                    }
                    if (method.equals("PUT")) {
                        putConfig(ex, id, q);
                        return;
                    }
                }
            }
            case 4 -> {
                if (seg.get(0).equals("apps") && seg.get(2).equals("lifecycle") && seg.get(3).equals("cancel")
                        && method.equals("POST")) {
                    if (caller == Caller.APP && !manager.config(id).map(c -> c.appApi().allowRestart()).orElse(false)) {
                        send(ex, 403, Map.of("code", "forbidden", "message", "app-api.allow-restart is off"));
                        return;
                    }
                    op(ex, () -> manager.cancelLifecycle(id, caller == Caller.APP));
                    return;
                }
                if (seg.get(0).equals("apps") && seg.get(2).equals("update") && method.equals("POST")) {
                    Optional<AppConfig> cfg = manager.config(id);
                    if (cfg.isEmpty()) {
                        send(ex, 404, Map.of("code", "unknown-app", "message", "no app named " + id));
                        return;
                    }
                    if (seg.get(3).equals("check")) {
                        if (caller == Caller.APP && !cfg.get().appApi().allowCheck()) {
                            send(ex, 403, Map.of("code", "forbidden", "message", "app-api.allow-check is off"));
                            return;
                        }
                        op(ex, () -> manager.checkUpdate(id));
                        return;
                    }
                    if (seg.get(3).equals("apply")) {
                        if (caller == Caller.APP && !cfg.get().appApi().allowApply()) {
                            send(ex, 403, Map.of("code", "forbidden", "message", "app-api.allow-apply is off"));
                            return;
                        }
                        boolean force = "true".equals(q.get("force"));
                        if (force && caller == Caller.APP) {
                            send(ex, 400, Map.of("code", "force-not-allowed", "message",
                                    "an app token cannot skip stop-check (force) - only the admin token can"));
                            return;
                        }
                        op(ex, () -> manager.applyUpdate(id, q.get("version"), force));
                        return;
                    }
                    if (seg.get(3).equals("cancel")) {
                        if (caller == Caller.APP && !cfg.get().appApi().allowApply()) {
                            send(ex, 403, Map.of("code", "forbidden", "message", "app-api.allow-apply is off"));
                            return;
                        }
                        op(ex, () -> manager.cancelUpdate(id));
                        return;
                    }
                }
            }
            default -> {
            }
        }
        send(ex, 404, Map.of("code", "not-found", "message", "no such endpoint: " + key));
    }

    /** 등록 요청 본문의 상한. */
    static final int MAX_REGISTER_BYTES = 64 * 1024;
    /** 설정 변경 요청 본문의 상한. */
    static final int MAX_CONFIG_BYTES = 64 * 1024;
    /** 로그에 적는 {@code X-Launcher-Actor} 의 길이 상한. */
    static final int MAX_ACTOR_CHARS = 100;

    /** {@code GET /launcher} — 런처 버전·설정 요약과, 이 런처가 갖춘 기능({@code features}: 콘솔이 버전 비교 대신 본다, DESIGN §9.7). */
    private Map<String, Object> launcherInfo() {
        LauncherSettings st = manager.settings();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        m.put("startedAt", startedAt.toString());
        m.put("configErrors", manager.configErrors());
        m.put("home", st.home().toAbsolutePath().normalize().toString());
        Map<String, Object> api = new LinkedHashMap<>();
        api.put("bind", st.apiBind());
        api.put("port", server == null ? st.apiPort() : server.getAddress().getPort());
        m.put("api", api);
        Map<String, Object> reg = new LinkedHashMap<>();
        reg.put("enabled", st.registerEnabled());
        reg.put("remote", st.registerRemote());
        m.put("register", reg);
        Map<String, Object> mon = new LinkedHashMap<>();
        mon.put("interval", Durations.format(st.monitor().interval()));
        mon.put("failureThreshold", st.monitor().failureThreshold());
        mon.put("updateCheck", st.monitor().updateCheck());
        m.put("monitor", mon);
        m.put("timeZone", st.timeZone().getId());
        m.put("features", List.of("config-api", "lifecycle"));
        return m;
    }

    /**
     * {@code PUT /apps/{id}/config[?dryRun=true]} — 본문은 JSON({@code {"set":{..},"remove":[..]}}), {@code If-Match} 필수. 브라우저에서 온 요청
     * ({@code Origin})은 받지 않는다 — 콘솔은 서버에서 부른다.
     */
    private void putConfig(HttpExchange ex, String id, Map<String, String> q) throws IOException {
        if (ex.getRequestHeaders().getFirst("Origin") != null) {
            send(ex, 403, Map.of("code", "browser", "message", "configuration changes from a web page are not taken"));
            return;
        }
        String type = ex.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.strip().toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            send(ex, 415, Map.of("code", "unsupported-media-type", "message", "Content-Type must be application/json"));
            return;
        }
        byte[] raw;
        try (InputStream in = ex.getRequestBody()) {
            raw = in.readNBytes(MAX_CONFIG_BYTES + 1);
        }
        if (raw.length > MAX_CONFIG_BYTES) {
            send(ex, 413, Map.of("code", "too-large", "message", "the change is larger than " + MAX_CONFIG_BYTES + " bytes"));
            return;
        }
        Map<String, Object> body;
        try {
            body = raw.length == 0 ? Map.of() : Json.parseObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Json.JsonException e) {
            send(ex, 400, Map.of("code", "bad-request", "message", "the body is not a JSON object"));
            return;
        }
        String actor = ex.getRequestHeaders().getFirst("X-Launcher-Actor");
        if (actor != null) {
            actor = actor.replaceAll("[\\p{Cntrl}]", "").strip();
            if (actor.length() > MAX_ACTOR_CHARS) actor = actor.substring(0, MAX_ACTOR_CHARS);
            if (actor.isEmpty()) actor = null;
        }
        String a = actor;
        op(ex, () -> manager.updateConfig(id, ex.getRequestHeaders().getFirst("If-Match"), body, "true".equals(q.get("dryRun")), a));
    }

    /**
     * {@code POST /register} — 브라우저에서 온 요청({@code Origin} 헤더)과 JSON 이 아닌 본문은 받지 않는다: JSON 본문은 브라우저가 CORS 사전 요청을
     * 먼저 보내는데 이 서버는 그것에 답하지 않으므로, 웹 페이지의 스크립트가 등록을 보낼 수 없다. 이 PC · 서브넷 판정과 나머지는 {@link AppManager#register}.
     */
    private void register(HttpExchange ex, String method) throws IOException {
        if (!method.equals("POST")) {
            send(ex, 405, Map.of("code", "method-not-allowed", "message", "POST /register"));
            return;
        }
        if (ex.getRequestHeaders().getFirst("Origin") != null) {
            send(ex, 403, Map.of("code", "browser", "message", "registrations from a web page are not taken"));
            return;
        }
        String type = ex.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.strip().toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            send(ex, 415, Map.of("code", "unsupported-media-type", "message", "Content-Type must be application/json"));
            return;
        }
        byte[] raw;
        try (InputStream in = ex.getRequestBody()) {
            raw = in.readNBytes(MAX_REGISTER_BYTES + 1);
        }
        if (raw.length > MAX_REGISTER_BYTES) {
            send(ex, 413, Map.of("code", "too-large", "message", "the registration is larger than " + MAX_REGISTER_BYTES + " bytes"));
            return;
        }
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Json.JsonException e) {
            send(ex, 400, Map.of("code", "bad-request", "message", "the body is not a JSON object"));
            return;
        }
        InetAddress from = ex.getRemoteAddress().getAddress();
        InetSocketAddress local = ex.getLocalAddress();
        String host = local.getAddress().getHostAddress().replaceAll("%.*", "");
        String seen = "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + local.getPort();
        OpResult r = manager.register(body, from, seen);
        send(ex, r.status(), r.body());
    }

    /** 생명주기 알림 본문의 상한. */
    static final int MAX_LIFECYCLE_BYTES = 4 * 1024;

    /**
     * {@code POST /apps/{id}/lifecycle} — 앱이 자기 생명주기를 알린다(DESIGN §9.8). 그 앱의 앱 토큰만 받는다(앱용 API 를 쓰지 않는 앱의 토큰,
     * 원격 앱의 조회 전용 토큰 포함). 관리자 토큰은 받지 않는다 — 앱이 보내는 알림이다.
     */
    private void lifecycle(HttpExchange ex, String method, String id, String token) throws IOException {
        if (Tokens.equal(adminToken, token)) {
            send(ex, 403, Map.of("code", "forbidden", "message", "lifecycle notices come from the app itself - use its app token"));
            return;
        }
        if (!manager.lifecycleTokenValid(id, token)) {
            send(ex, 401, Map.of("code", "unauthorized", "message", "missing or wrong bearer token"));
            return;
        }
        if (!method.equals("POST")) {
            send(ex, 405, Map.of("code", "method-not-allowed", "message", "POST /apps/{id}/lifecycle"));
            return;
        }
        String type = ex.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.strip().toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            send(ex, 415, Map.of("code", "unsupported-media-type", "message", "Content-Type must be application/json"));
            return;
        }
        byte[] raw;
        try (InputStream in = ex.getRequestBody()) {
            raw = in.readNBytes(MAX_LIFECYCLE_BYTES + 1);
        }
        if (raw.length > MAX_LIFECYCLE_BYTES) {
            send(ex, 413, Map.of("code", "too-large", "message", "the notice is larger than " + MAX_LIFECYCLE_BYTES + " bytes"));
            return;
        }
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Json.JsonException e) {
            send(ex, 400, Map.of("code", "bad-request", "message", "the body is not a JSON object"));
            return;
        }
        op(ex, () -> manager.lifecycle(id, body));
    }

    private void op(HttpExchange ex, Supplier<OpResult> action) throws IOException {
        OpResult r = action.get();
        send(ex, r.status(), r.body());
    }

    private void logs(HttpExchange ex, String id, Map<String, String> q) throws IOException {
        Optional<String> f = manager.logFile(id);
        if (manager.config(id).isEmpty()) {
            send(ex, 404, Map.of("code", "unknown-app", "message", "no app named " + id));
            return;
        }
        int tail = 200;
        try {
            tail = Math.max(1, Math.min(5000, Integer.parseInt(q.getOrDefault("tail", "200"))));
        } catch (NumberFormatException ignored) {
            // 기본값
        }
        List<String> lines = f.isPresent() && Files.isRegularFile(Path.of(f.get())) ? tail(Path.of(f.get()), tail) : List.of();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", f.orElse(null));
        m.put("lines", lines);
        send(ex, 200, m);
    }

    /** 파일 끝의 줄 몇 개 — 끝에서 최대 1MB 만 읽는다. */
    static List<String> tail(Path file, int n) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long len = raf.length();
            long start = Math.max(0, len - 1_048_576);
            byte[] buf = new byte[(int) (len - start)];
            raf.seek(start);
            raf.readFully(buf);
            String[] all = new String(buf, StandardCharsets.UTF_8).split("\\R");
            int from = Math.max(start > 0 ? 1 : 0, all.length - n);
            return List.of(all).subList(Math.min(from, all.length), all.length);
        }
    }

    private static String bearer(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) return null;
        return h.substring(7).strip();
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
