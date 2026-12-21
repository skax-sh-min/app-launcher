package com.applauncher.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 생명주기 알림 — 앱이 스스로 끝날 때 런처에 종료를 미리 알린다({@code POST /apps/{id}/lifecycle}, DESIGN §9.8). 런처는 이 알림을 힌트로만 쓰고
 * 판정은 자기 확인(프로세스 종료 · 상태 확인)으로 한다: "앱이 스스로 종료" 를 크래시와 구분하고, 다른 PC 의 앱이 내려간 것을 곧바로 안다.
 *
 * <p><b>앱에 영향이 없게</b>: 한 번만 보내고 다시 하지 않는다. 데몬 스레드에서 보내고(연결 300ms · 전체 2초) 부른 쪽은 최대
 * {@link #WAIT} 만 기다린다 — 종료를 2초 넘게 늦추지 않는다. 실패는 로그 한 줄로 끝난다.
 *
 * <p>보내지 않는 때: 꺼짐 · 준비({@link #markReady}) 전(기동 실패는 크래시다) · 런처가 종료를 요청했다({@link #launcherRequestedShutdown} —
 * 런처가 이미 안다) · 런처 주소나 앱 토큰이 없다(런처와 무관한 앱).
 *
 * <p>런처 주소: {@code LAUNCHER_API_URL}, 없으면 {@code LAUNCHER_LIFECYCLE_URL}(런처가 토큰을 넘기는 모든 앱에 준다). 스스로 등록한 앱은
 * 등록한 런처 주소({@link #useRegistration}). 주소의 호스트는 루프백 · 이 PC 의 IP · 같은 서브넷의 IP 리터럴만 — 아니면 토큰을 싣지 않는다.
 *
 * <p><b>생존 알림</b>({@code event=alive}, DESIGN §9.8.3): 준비가 끝나고 런처 주소와 토큰이 있으면 데몬 스레드 하나가
 * {@link #DEFAULT_ALIVE_INTERVAL}(±20%)마다 보낸다 — 잠깐 답하지 않아 감시가 멈춘({@code OFFLINE}) 앱을 런처가 다시 감시하게 한다. 런처가
 * 토큰을 모르면({@code 401}) 스스로 등록한 앱은 {@link #onTokenRejected} 로 등록을 다시 하게 하고, 런처가 띄운 앱은 그만둔다. 이 알림을 모르는
 * 옛 런처({@code 404} · {@code 400})에도 그만둔다. 종료 예고를 보낸 뒤에는 보내지 않는다.
 *
 * <p>Spring 이 없는 앱은 준비가 끝난 뒤 {@link #install()} 을 한 번 부른다 — JVM 종료 hook 에서 보낸다.
 */
public final class LauncherLifecycle {

    private static final Logger LOG = Logger.getLogger(LauncherLifecycle.class.getName());

    public static final String ENV_LIFECYCLE_URL = "LAUNCHER_LIFECYCLE_URL";
    public static final String ENV_ENABLED = "APP_LAUNCHER_LIFECYCLE";
    static final Duration CONNECT_TIMEOUT = Duration.ofMillis(300);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);
    /** 종료 스레드가 기다리는 최대 시간. */
    static final Duration WAIT = Duration.ofSeconds(2);
    static final int MAX_REASON = 200;
    /** 생존 알림의 기본 간격 — 앱마다 ±20% 흩뜨린다. */
    public static final Duration DEFAULT_ALIVE_INTERVAL = Duration.ofMinutes(5);

    /**
     * 보낸 결과.
     *
     * @param status 런처의 HTTP 상태. 보내지 않았거나 연결하지 못했으면 0
     * @param detail 보내지 않은 사유 · 실패 사유 · 런처의 code
     */
    public record Outcome(boolean sent, int status, String detail) {
        static Outcome skipped(String why) {
            return new Outcome(false, 0, why);
        }
    }

    private final boolean enabled;
    private volatile String url;
    private volatile String token;
    private volatile String appId;
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean launcherStopping = new AtomicBoolean();
    private final AtomicBoolean announced = new AtomicBoolean();
    private final AtomicBoolean installed = new AtomicBoolean();
    private volatile HttpClient http;
    private volatile Duration aliveInterval = DEFAULT_ALIVE_INTERVAL;
    /** 토큰을 등록으로 받았는가 — 런처가 토큰을 모르면 등록을 다시 할 수 있다. */
    private volatile boolean fromRegistration;
    private volatile Runnable onTokenRejected;
    private final Object aliveLock = new Object();
    private Thread aliveThread;
    /** 생존 알림을 그만뒀다 — 옛 런처 · 토큰 거절(런처가 띄운 앱) · 종료. */
    private volatile boolean aliveStopped;
    private volatile String aliveProblem;

    /**
     * @param enabled false 면 아무것도 보내지 않는다
     * @param url     런처 주소(앱용 API 와 같은 기본 주소). 비면 보내지 않는다
     */
    public LauncherLifecycle(boolean enabled, String url, String token, String appId) {
        this.enabled = enabled;
        this.url = clean(url);
        this.token = clean(token);
        this.appId = clean(appId);
    }

    /**
     * 런처가 넘긴 값과 환경변수로 — {@code settings.url()}(LAUNCHER_API_URL), 없으면 {@code LAUNCHER_LIFECYCLE_URL}. 켜기는
     * {@code enabled}(앱 설정, null 이면 {@code APP_LAUNCHER_LIFECYCLE}, 그것도 없으면 true) 이면서 {@code settings.enabled()}.
     */
    public static LauncherLifecycle of(LauncherSettings settings, Boolean enabled, Map<String, String> env) {
        boolean on = settings.enabled() && (enabled != null ? enabled : !"false".equalsIgnoreCase(clean(env.get(ENV_ENABLED))));
        String u = settings.url().isEmpty() ? clean(env.get(ENV_LIFECYCLE_URL)) : settings.url();
        return new LauncherLifecycle(on, u, settings.token(), settings.appId());
    }

    /** {@link #of(LauncherSettings, Boolean, Map)} 에 프로세스 환경변수. */
    public static LauncherLifecycle of(LauncherSettings settings, Boolean enabled) {
        return of(settings, enabled, System.getenv());
    }

    /** 스스로 등록한 앱 — 등록한 런처 주소와 받은 토큰 · 앱 id 로 알린다(메모리에만). 생존 알림도 이때부터. */
    public void useRegistration(String launcherUrl, String token, String appId) {
        this.url = clean(launcherUrl);
        this.token = clean(token);
        if (appId != null && !appId.isBlank()) this.appId = appId.strip();
        fromRegistration = true;
        aliveProblem = null;
        startAlive();
    }

    /** 생존 알림의 간격 — {@link #markReady} 전에. 0 이하면 보내지 않는다. */
    public LauncherLifecycle aliveInterval(Duration interval) {
        this.aliveInterval = interval == null ? DEFAULT_ALIVE_INTERVAL : interval;
        return this;
    }

    /** 런처가 등록으로 받은 토큰을 모를 때({@code 401}) 부를 것 — 보통 등록을 처음부터 다시 한다({@link LauncherConnection#lost}). */
    public LauncherLifecycle onTokenRejected(Runnable action) {
        this.onTokenRejected = action;
        return this;
    }

    /** 앱이 요청을 받을 준비가 됐다 — 이 뒤의 종료만 알린다. 생존 알림도 이때부터. */
    public void markReady() {
        ready.set(true);
        startAlive();
    }

    // ── 생존 알림 ──

    private void startAlive() {
        if (!enabled || aliveInterval.isZero() || aliveInterval.isNegative() || !ready.get() || aliveStopped) return;
        if (url.isEmpty() || token.isEmpty()) return;          // 런처와 무관한 앱 — 등록하면 그때 시작한다
        synchronized (aliveLock) {
            if (aliveThread != null && aliveThread.isAlive()) return;
            Thread t = new Thread(this::aliveLoop, "app-launcher-alive");
            t.setDaemon(true);
            aliveThread = t;
            t.start();
        }
    }

    private void aliveLoop() {
        boolean failureLogged = false;
        while (!aliveStopped && !announced.get()) {
            long base = aliveInterval.toMillis();
            long wait = (long) (base * (0.8 + 0.4 * java.util.concurrent.ThreadLocalRandom.current().nextDouble()));
            try {
                Thread.sleep(Math.max(1, wait));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (aliveStopped || announced.get() || launcherStopping.get()) return;
            if (skipReason() != null) continue;                // 토큰을 다시 받는 중 등
            Outcome o = sendAlive();
            if (o.sent() && o.status() / 100 == 2) {
                failureLogged = false;
                continue;
            }
            if (o.status() == 401) {
                Runnable again = onTokenRejected;
                if (fromRegistration && again != null) {
                    LOG.log(Level.INFO, "[app-launcher] the launcher no longer knows this app - registering again");
                    token = "";                                // 새 토큰을 받을 때까지 보내지 않는다
                    aliveProblem = "the launcher no longer knows this app's token - registering again";
                    again.run();
                    return;                                    // 등록되면 useRegistration 이 다시 시작한다
                }
                stopAlive("the launcher rejected this app's token (it was rotated?) - alive notices stop until the app restarts");
                return;
            }
            if (o.status() == 404 || o.status() == 400) {
                stopAlive("the launcher does not take alive notices (older launcher)");
                return;
            }
            if (!failureLogged) {
                LOG.log(Level.INFO, "[app-launcher] could not send an alive notice: {0}", o.detail());
                failureLogged = true;
            }
        }
    }

    private void stopAlive(String why) {
        aliveStopped = true;
        aliveProblem = why;
        LOG.log(Level.INFO, "[app-launcher] {0}", why);
    }

    /** 생존 알림을 한 번 보낸다 — 시험과 생존 알림 스레드. */
    Outcome sendAlive() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "alive");
        body.put("pid", ProcessHandle.current().pid());
        return send(body);
    }

    /** 생존 알림이 멈춘 사유, 보내는 중이면 null. */
    public String aliveProblem() {
        return aliveProblem;
    }

    /** 런처가 종료를 요청했다 — 런처가 이미 알므로 알리지 않는다. */
    public void launcherRequestedShutdown() {
        launcherStopping.set(true);
    }

    /**
     * Spring 이 없는 앱 — 준비가 끝난 뒤 한 번 부른다. 준비 표시를 하고, JVM 이 끝날 때(창 닫기 · Ctrl+C · SIGTERM · {@code System.exit})
     * 종료 예고를 보내는 hook 을 건다. 강제 종료 · 정전에는 hook 이 돌지 않는다 — 그때는 런처의 감시가 잡는다.
     */
    public void install() {
        markReady();
        if (!installed.compareAndSet(false, true)) return;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> announceStopping("shutdown-hook"), "app-launcher-lifecycle-hook"));
    }

    /** 보낼 수 있는가 — 보낼 수 없으면 사유, 있으면 null. */
    String skipReason() {
        if (!enabled) return "turned off";
        if (!ready.get()) return "the app never became ready";
        if (launcherStopping.get()) return "the launcher asked the app to shut down";
        if (url.isEmpty() || token.isEmpty() || appId.isEmpty()) return "not managed by a launcher";
        String host;
        try {
            URI u = URI.create(url);
            if (!"http".equals(u.getScheme()) || u.getHost() == null) return "the launcher URL is not http://<ip>:<port>";
            host = u.getHost();
        } catch (IllegalArgumentException e) {
            return "the launcher URL is not a URL";
        }
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (!host.equalsIgnoreCase("localhost") && Hosts.classify(host) == Hosts.Where.OTHER) {
            return "the launcher host " + host + " is not this PC or its subnet";
        }
        return null;
    }

    /**
     * 종료 예고를 보낸다 — 한 번만. 데몬 스레드에서 보내고 최대 {@link #WAIT} 만 기다린다. 다시 하지 않는다.
     *
     * @param reason 보이기용 짧은 글(예: {@code context-closed})
     */
    public Outcome announceStopping(String reason) {
        String skip = skipReason();
        if (skip != null) return Outcome.skipped(skip);
        if (!announced.compareAndSet(false, true)) return Outcome.skipped("already announced");
        aliveStopped = true;                                   // 끝나는 중 — 생존 알림은 그만
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "stopping");
        body.put("pid", ProcessHandle.current().pid());
        String r = clean(reason);
        body.put("reason", r.length() > MAX_REASON ? r.substring(0, MAX_REASON) : r);
        java.util.concurrent.atomic.AtomicReference<Outcome> result = new java.util.concurrent.atomic.AtomicReference<>(
                new Outcome(false, 0, "no answer within " + WAIT.toMillis() + "ms"));
        Thread t = new Thread(() -> result.set(send(body)), "app-launcher-lifecycle");
        t.setDaemon(true);
        t.start();
        try {
            t.join(WAIT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Outcome o = result.get();
        if (o.sent() && o.status() / 100 == 2) {
            LOG.log(Level.INFO, "[app-launcher] told the launcher this app is shutting down ({0})", o.detail());
        } else if (o.status() == 404) {
            LOG.log(Level.INFO, "[app-launcher] the launcher does not take shutdown notices (older launcher)");
        } else {
            LOG.log(Level.INFO, "[app-launcher] could not tell the launcher this app is shutting down: {0}", o.detail());
        }
        return o;
    }

    private Outcome send(Map<String, Object> body) {
        try {
            HttpClient c = http;
            if (c == null) {
                c = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
                http = c;
            }
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/apps/" + appId + "/lifecycle")).timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "app-launcher-client")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8)).build();
            HttpResponse<String> r = c.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String code;
            try {
                code = Json.str(Json.parseObject(r.body()), "code");
            } catch (RuntimeException e) {
                code = "HTTP " + r.statusCode();
            }
            return new Outcome(true, r.statusCode(), code == null ? "HTTP " + r.statusCode() : code);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(false, 0, "interrupted");
        } catch (Exception e) {
            return new Outcome(false, 0, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
    }

    /** 토큰은 싣지 않는다. */
    @Override
    public String toString() {
        return "LauncherLifecycle[enabled=" + enabled + ", url=" + url + ", appId=" + appId + ", token=" + (token.isEmpty() ? "(none)" : "***")
                + ", ready=" + ready.get() + "]";
    }

    private static String clean(String v) {
        return v == null ? "" : v.strip();
    }
}
