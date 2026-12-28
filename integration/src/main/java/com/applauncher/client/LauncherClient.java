package com.applauncher.client;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * 런처 <b>앱용 API</b>(DESIGN §9.3)를 부르는 클라이언트 — 앱의 "새 버전" 화면과 배지가 이것을 통해 읽는다.
 *
 * <p>규칙 (DESIGN §9.5 · §10.1.1):
 * <ul>
 *   <li>런처 주소가 없으면 {@link Mode#UNMANAGED} 이고 <b>밖으로 아무 요청도 나가지 않는다</b>.</li>
 *   <li>주소는 <b>이 PC 와 그 서브넷</b>만 받는다(루프백 · 이 PC 의 IP · 같은 서브넷의 IP 리터럴과 {@code localhost} — 이름은 해석하지 않는다).
 *       아니면 {@link Mode#CONFIG_ERROR} 로 보이고 부르지 않는다 — 앱 토큰이 바깥으로 나가지 않게(DESIGN §9.5, §9.6).</li>
 *   <li>런처 밖에서 실행돼 스스로 등록한 앱은 등록 응답의 주소·토큰을 쓴다({@link #useRegistration}).</li>
 *   <li>연결·조회 3초. 런처가 응답하지 않아도 앱 동작에는 영향이 없다({@link #status()} 는 예외를 던지지 않는다).</li>
 *   <li>조회 결과는 {@link #CACHE_TTL} 동안 재사용한다 — 화면 폴링이 런처로 그대로 가지 않게. 확인·적용·취소는 캐시를 버린다.</li>
 *   <li>토큰은 이 객체 밖으로 나가지 않는다(결과·예외·{@code toString} 에 싣지 않는다).</li>
 * </ul>
 * 스레드 안전하다.
 */
public class LauncherClient {

    private static final Logger LOG = Logger.getLogger(LauncherClient.class.getName());

    public static final Duration CACHE_TTL = Duration.ofSeconds(30);
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    /** 즉시 확인은 런처가 결과를 저장할 때까지(최대 30초) 기다렸다 돌려준다. */
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(35);
    static final Duration APPLY_TIMEOUT = Duration.ofSeconds(40);
    private static final Pattern APP_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Pattern VERSION = Pattern.compile("v?[0-9][0-9A-Za-z.+-]{0,63}");
    private static final int MAX_REASON = 300;

    /** 큰 갈래 — 화면은 이것으로 문구를 고른다. */
    public enum Mode {
        /** 연동이 꺼져 있다(설정). */
        OFF,
        /** 런처로 실행되지 않았다 — 주소가 없다. */
        UNMANAGED,
        /** 주소·토큰·앱 id 가 맞지 않다 — 부르지 않는다. */
        CONFIG_ERROR,
        /** 불렀지만 답을 못 받았거나 2xx 가 아니다. */
        UNREACHABLE,
        /** 런처의 답이 있다. */
        OK
    }

    /** 진행 중인 업데이트 — 대기 중({@code stage=waiting-stop})이면 사유와 마감 시각도. */
    public record Job(String version, String stage, String waitingSince, String waitReason, String waitDeadline) {
    }

    /** 일반 중지·재시작의 stop-check 대기 상태. */
    public record LifecycleOperation(String operation, String stage, String waitingSince, String waitReason, String waitDeadline) {
    }

    /** 런처가 돌려준 업데이트 상태(§9.3). 모르는 필드는 버린다. {@code lastResult} 는 런처의 결과 파일 그대로(status · version · from · reason · at · backup · restore · hook.*). */
    public record Update(String source, String current, String latest, boolean available, String notes, String checkedAt,
                         String checkError, Job job, Map<String, String> lastResult, LifecycleOperation lifecycleOperation,
                         Map<String, String> lastLifecycleResult, boolean canCheck, boolean canApply, boolean canRestart) {
        public Update(String source, String current, String latest, boolean available, String notes, String checkedAt,
                      String checkError, Job job, Map<String, String> lastResult, boolean canCheck, boolean canApply,
                      boolean canRestart) {
            this(source, current, latest, available, notes, checkedAt, checkError, job, lastResult, null, null,
                    canCheck, canApply, canRestart);
        }
    }

    /** 화면이 그리는 전부. {@code message} 는 {@code OK} 가 아닐 때의 사유(영문). */
    public record Status(Mode mode, String message, String appId, String launcherUrl, Instant fetchedAt, Update update) {
        public boolean updateAvailable() {
            return mode == Mode.OK && update != null && update.available();
        }
    }

    private final LauncherSettings settings;
    private final URI base;
    private final String configError;
    /** 자동 등록으로 받은 주소·토큰 — 런처가 띄운 앱(환경변수가 있는 앱)은 쓰지 않는다. */
    private volatile Registered registered;

    private record Registered(URI base, String token, String appId) {
    }
    private final HttpClient http;
    private final Clock clock;
    private volatile Status cached;

    public LauncherClient(LauncherSettings settings) {
        this(settings, Clock.systemUTC());
    }

    public LauncherClient(LauncherSettings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        String error = null;
        URI parsed = null;
        if (settings.managed()) {
            String raw = settings.url();
            if (!APP_ID.matcher(settings.appId()).matches()) error = "the app id is not [a-z0-9][a-z0-9-]{0,39}: '" + settings.appId() + "'";
            try {
                parsed = URI.create(raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw);
                if (!"http".equals(parsed.getScheme()) && !"https".equals(parsed.getScheme()) || parsed.getHost() == null) {
                    error = "the launcher URL is not an http(s) URL: " + raw;
                } else if (Hosts.classify(parsed.getHost()) == Hosts.Where.OTHER) {
                    error = "the launcher URL must be on this machine or its subnet (an IP address) so the app token stays inside: " + raw;
                }
            } catch (IllegalArgumentException e) {
                error = "the launcher URL cannot be read: " + raw;
            }
            if (error == null && settings.token().isEmpty()) error = "there is a launcher URL but no app token (" + LauncherSettings.ENV_TOKEN + ")";
        }
        this.base = error == null ? parsed : null;
        this.configError = error;
        if (error != null) LOG.log(Level.SEVERE, "[app-launcher] {0} - the launcher is not called", error);
        else if (managed()) LOG.log(Level.INFO, "[app-launcher] running under app-launcher - app id {0}, launcher {1}", new Object[] {settings.appId(), base});
    }

    public LauncherSettings settings() {
        return settings;
    }

    /** 연동이 켜져 있고 주소·토큰이 다 맞다 — 런처를 부를 수 있다. */
    public boolean managed() {
        return settings.enabled() && (base != null && configError == null || registered != null);
    }

    public String appId() {
        Registered r = registered;
        return r != null ? r.appId() : settings.appId();
    }

    /**
     * 자동 등록(DESIGN §9.6)의 응답으로 받은 런처 주소와 앱 토큰을 쓴다 — 런처가 띄운 앱(환경변수의 주소가 있는 앱)이면 무시한다. 주소가 없으면
     * (런처가 앱용 API 를 열지 않은 앱) 그대로 둔다. 주소가 이 PC · 서브넷이 아니면 쓰지 않는다.
     */
    public void useRegistration(String apiUrl, String token, String appId) {
        if (base != null || !settings.enabled() || apiUrl == null || apiUrl.isBlank() || token == null || token.isBlank()) return;
        try {
            URI u = URI.create(apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl);
            if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme()) || u.getHost() == null
                    || Hosts.classify(u.getHost()) == Hosts.Where.OTHER) {
                LOG.log(Level.WARNING, "[app-launcher] ignoring the launcher URL from the registration: {0}", apiUrl);
                return;
            }
            registered = new Registered(u, token.strip(), appId == null || appId.isBlank() ? settings.appId() : appId.strip());
            cached = null;
        } catch (IllegalArgumentException e) {
            LOG.log(Level.WARNING, "[app-launcher] ignoring the launcher URL from the registration: {0}", apiUrl);
        }
    }

    private URI currentBase() {
        Registered r = registered;
        return base != null ? base : r == null ? null : r.base();
    }

    /** 설정 오류의 사유, 없으면 null. */
    public String configError() {
        return configError;
    }

    // ── 조회 ─────────────────────────────────────────────────────────────────

    /** 화면이 읽는 상태 — {@link #CACHE_TTL} 안의 결과는 다시 묻지 않는다. 예외를 던지지 않는다. */
    public Status status() {
        Status s = cached;
        if (fresh(s)) return s;
        synchronized (this) {
            // 캐시가 끝난 순간 여러 요청이 한꺼번에 오면 첫 요청만 런처에 묻고 나머지는 그 결과를 쓴다
            s = cached;
            return fresh(s) ? s : refresh();
        }
    }

    private boolean fresh(Status s) {
        return s != null && s.fetchedAt() != null && Duration.between(s.fetchedAt(), clock.instant()).compareTo(CACHE_TTL) < 0;
    }

    /** 캐시를 버리고 다시 묻는다. 예외를 던지지 않는다. */
    public synchronized Status refresh() {
        URI current = currentBase();
        String url = settings.url().isEmpty() ? current == null ? null : current.toString() : settings.url();
        if (!settings.enabled()) return cached = new Status(Mode.OFF, "the launcher integration is turned off", appId(), null, null, null);
        if (configError != null) return cached = new Status(Mode.CONFIG_ERROR, configError, appId(), url, null, null);
        if (current == null) return cached = new Status(Mode.UNMANAGED, "not started by app-launcher", appId(), null, null, null);
        Instant now = clock.instant();
        try {
            HttpResponse<String> r = send("GET", "/apps/" + appId() + "/update", TIMEOUT);
            if (r.statusCode() != 200) {
                return cached = new Status(Mode.UNREACHABLE, "the launcher answered " + r.statusCode() + ": " + reason(r), appId(), url, now, null);
            }
            return cached = new Status(Mode.OK, null, appId(), url, now, parseUpdate(r.body()));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "[app-launcher] could not read the update status: {0}", e.toString());
            return cached = new Status(Mode.UNREACHABLE, "cannot reach the launcher: " + e.getClass().getSimpleName(), appId(), url, now, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Status(Mode.UNREACHABLE, "interrupted", appId(), url, now, null);
        }
    }

    // ── 동작 ─────────────────────────────────────────────────────────────────

    /** 지금 확인 — 런처가 결과를 저장할 때까지 기다린다. 거절(간격 제한 429 등)은 {@link LauncherException}. */
    public Status check() {
        post("/apps/" + appId() + "/update/check", CHECK_TIMEOUT);
        return refresh();
    }

    /**
     * 적용 요청 — 런처가 202 를 주면 진행은 런처 몫이다(정지 확인 뒤 이 앱이 멈췄다가 새 버전으로 뜬다). {@code version} 은 사용자가 화면에서 본
     * 최신 버전을 그대로 넘긴다 — 런처가 최신과 다르면 400 으로 거절한다.
     */
    public void apply(String version) {
        if (version == null || !VERSION.matcher(version.strip()).matches()) {
            throw new LauncherException(400, "not a version: " + version);
        }
        post("/apps/" + appId() + "/update/apply?version=" + URLEncoder.encode(version.strip(), StandardCharsets.UTF_8), APPLY_TIMEOUT);
    }

    /** 정지 확인을 기다리는 업데이트를 취소한다(§7.3). 대기 중이 아니면 런처가 409. */
    public void cancel() {
        post("/apps/" + appId() + "/update/cancel", TIMEOUT);
    }

    /** 정지 확인을 기다리는 이 앱의 재시작 요청을 취소한다. 대기 중이 아니면 런처가 409. */
    public void cancelLifecycle() {
        post("/apps/" + appId() + "/lifecycle/cancel", TIMEOUT);
    }

    /**
     * 이 앱의 재시작을 요청한다 — 설정(LLM 등)을 바꾼 뒤 적용할 때. 런처가 202 를 주면 약 5초 뒤 stop-check 대기를 시작하고, 준비되면
     * 정상 종료한 뒤 다시 띄운다.
     * 런처 설정 {@code app-api.allow-restart=true} 가 필요하고(아니면 403), 30초 안에 다시 요청하면 429. 거절은 {@link LauncherException}.
     */
    public void restart() {
        post("/apps/" + appId() + "/restart", TIMEOUT);
    }

    // ── 내부 ─────────────────────────────────────────────────────────────────

    private void post(String path, Duration timeout) {
        if (!managed()) {
            throw new LauncherException(409, configError != null ? configError
                    : !settings.enabled() ? "the launcher integration is turned off" : "not started by app-launcher");
        }
        try {
            HttpResponse<String> r = send("POST", path, timeout);
            if (r.statusCode() / 100 != 2) throw new LauncherException(r.statusCode(), reason(r));
        } catch (IOException e) {
            throw new LauncherException(503, "cannot reach the launcher: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LauncherException(503, "interrupted");
        } finally {
            cached = null;
        }
    }

    private HttpResponse<String> send(String method, String path, Duration timeout) throws IOException, InterruptedException {
        Registered r = registered;
        String token = base != null ? settings.token() : r.token();
        HttpRequest req = HttpRequest.newBuilder(URI.create(currentBase() + path)).timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .header("User-Agent", "app-launcher-client")
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static Update parseUpdate(String body) {
        if (!(Json.parse(body) instanceof Map<?, ?> m)) throw new IllegalArgumentException("the update status is not a JSON object");
        Job job = null;
        if (m.get("job") instanceof Map<?, ?> j) {
            job = new Job(str(j.get("version")), str(j.get("stage")), str(j.get("waitingSince")), str(j.get("waitReason")),
                    str(j.get("waitDeadline")));
        }
        Map<String, String> last = null;
        if (m.get("lastResult") instanceof Map<?, ?> r) {
            Map<String, String> copy = new LinkedHashMap<>();
            r.forEach((k, v) -> copy.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
            last = Collections.unmodifiableMap(copy);
        }
        LifecycleOperation lifecycle = null;
        if (m.get("lifecycleOperation") instanceof Map<?, ?> o) {
            lifecycle = new LifecycleOperation(str(o.get("operation")), str(o.get("stage")), str(o.get("waitingSince")),
                    str(o.get("waitReason")), str(o.get("waitDeadline")));
        }
        Map<String, String> lastLifecycle = null;
        if (m.get("lastLifecycleResult") instanceof Map<?, ?> r) {
            Map<String, String> copy = new LinkedHashMap<>();
            r.forEach((k, v) -> copy.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
            lastLifecycle = Collections.unmodifiableMap(copy);
        }
        return new Update(str(m.get("source")), str(m.get("current")), str(m.get("latest")), Boolean.TRUE.equals(m.get("available")),
                str(m.get("notes")), str(m.get("checkedAt")), str(m.get("checkError")), job, last,
                lifecycle, lastLifecycle,
                Boolean.TRUE.equals(m.get("canCheck")), Boolean.TRUE.equals(m.get("canApply")), Boolean.TRUE.equals(m.get("canRestart")));
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    /** 런처 오류 본문의 {@code message} — 없으면 상태 코드만. 런처가 준 글자라 길이를 자른다. */
    private static String reason(HttpResponse<String> r) {
        try {
            if (Json.parse(r.body()) instanceof Map<?, ?> m && m.get("message") != null) {
                String s = m.get("message").toString();
                return s.length() > MAX_REASON ? s.substring(0, MAX_REASON) + "…" : s;
            }
        } catch (RuntimeException ignored) {
            // JSON 이 아니다
        }
        return "HTTP " + r.statusCode();
    }

    @Override
    public String toString() {
        return "LauncherClient[" + settings + "]";
    }
}
