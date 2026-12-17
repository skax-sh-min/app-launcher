package com.applauncher.client;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 자동 등록 — 런처 밖에서 실행된 앱이 같은 PC(또는 같은 서브넷의 PC)의 런처에 스스로 등록한다(DESIGN §9.6). 감지는 따로 하지 않는다: 등록 요청에
 * 연결이 안 되면 런처가 없는 것이고, 간격을 두 배씩 늘리며 다시 하다가({@link RegistrationSettings#retryDelays()} — 기본 1·2·4·8분) 그만둔다
 * (PC 가 켜질 때 앱이 런처보다 먼저 뜰 수 있지만, 런처 없이 실행되는 앱도 있다).
 *
 * <ul>
 *   <li>런처가 같은 PC 면 {@code java -jar <jar 하나>} 로 실행됐을 때만 등록한다 — 런처는 그렇게만 다시 띄울 수 있다. pid · jar · java ·
 *       JVM 인자(디버거는 런처가 뺀다) · 앱 인자 · 고른 환경변수를 싣는다.</li>
 *   <li>런처가 다른 PC 면 상태 확인 · 정상 종료 URL 과 버전만 싣는다 — 런처는 그 PC 에서 아무것도 실행하지 않는다.</li>
 *   <li>받은 앱 토큰은 메모리에만 둔다 — {@link LauncherRequestGuard#useRegistration} · {@link LauncherClient#useRegistration}.</li>
 * </ul>
 */
public final class LauncherRegistration {

    private static final Logger LOG = Logger.getLogger(LauncherRegistration.class.getName());
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    /** 런처가 파일을 쓰고 프로세스에 붙는 동안 기다린다. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(40);

    /** 앱이 내놓는 URL — 앱 자신의 PC 기준(127.0.0.1). 다른 PC 의 런처는 호스트를 이 앱의 주소로 바꿔 적는다. 없으면 null. */
    public record Urls(String health, String stopCheck, String shutdown) {
    }

    /**
     * 런처의 답.
     *
     * @param result   {@code registered} · {@code adopted} · {@code known}, 거절이면 null
     * @param code     거절 사유 코드(예: {@code not-approved}, {@code id-taken}), 받아들였으면 결과와 같다
     * @param approved 같은 PC 앱이 승인됐는가. 원격 앱이면 null
     */
    public record Result(int status, String result, String code, String message, String appId, String token, String apiUrl,
                         Boolean approved, boolean remote, List<String> warnings) {
        /** 런처가 이 프로세스를 감시하고 토큰을 줬다. */
        public boolean accepted() {
            return token != null && !token.isEmpty();
        }

        /** 토큰은 싣지 않는다. */
        @Override
        public String toString() {
            return "Result[status=" + status + ", result=" + result + ", code=" + code + ", appId=" + appId + ", approved=" + approved
                    + ", remote=" + remote + ", message=" + message + "]";
        }
    }

    private final RegistrationSettings settings;
    private final Urls urls;
    private final List<String> args;
    private final HttpClient http;

    /**
     * @param args 앱 인자 그대로(런처가 다시 띄울 때 같은 인자를 준다). Spring 은 {@code ApplicationArguments#getSourceArgs()}
     */
    public LauncherRegistration(RegistrationSettings settings, Urls urls, List<String> args) {
        this.settings = settings;
        this.urls = urls;
        this.args = List.copyOf(args);
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public RegistrationSettings settings() {
        return settings;
    }

    /** 런처가 다른 PC 에 있는가 — {@code host} 가 같은 서브넷의 다른 주소. */
    public boolean remote() {
        return Hosts.classify(settings.host()) == Hosts.Where.SAME_SUBNET;
    }

    /** 등록하지 않을 사유. 등록할 수 있으면 null. */
    public String skipReason() {
        if (!settings.enabled()) return "turned off (app-launcher.register.enabled=false or APP_LAUNCHER_REGISTER=false)";
        if (settings.appId().isEmpty()) return "no app id (app-launcher.app-id, APP_LAUNCHER_APP_ID or spring.application.name)";
        if (!settings.appId().matches("[a-z0-9][a-z0-9-]{0,39}")) return "the app id is not [a-z0-9][a-z0-9-]{0,39}: '" + settings.appId() + "'";
        Hosts.Where where = Hosts.classify(settings.host());
        if (where == Hosts.Where.OTHER) {
            return "the launcher host " + settings.host() + " is not this PC or its subnet (an IP address is needed, names are not resolved)";
        }
        if (where == Hosts.Where.THIS_MACHINE && thisJar().isEmpty()) {
            return "not started with java -jar <one jar> - the launcher can only start an app that way";
        }
        if (where == Hosts.Where.SAME_SUBNET && (urls.health() == null || urls.health().isEmpty())) {
            return "no health URL - a launcher on another PC can only watch the app through it";
        }
        return null;
    }

    public String launcherUrl() {
        String h = settings.host();
        if (h.contains(":") && !h.startsWith("[")) h = "[" + h + "]";
        return "http://" + h + ":" + settings.port();
    }

    /** 보낼 본문 — {@link #skipReason()} 이 null 일 때. */
    Map<String, Object> body() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", settings.appId());
        version().ifPresent(v -> m.put("version", v));
        m.put("home", Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().toString());
        if (!remote()) {
            m.put("pid", ProcessHandle.current().pid());
            thisJar().ifPresent(j -> m.put("jar", j.toString()));
            m.put("javaBin", Path.of(System.getProperty("java.home"), "bin", windows() ? "java.exe" : "java").toString());
            m.put("javaOpts", new ArrayList<>(ManagementFactory.getRuntimeMXBean().getInputArguments()));
            m.put("args", new ArrayList<>(args));
            Map<String, String> env = new LinkedHashMap<>();
            for (String name : settings.envNames()) {
                String v = System.getenv(name);
                if (v != null) env.put(name, v);
            }
            m.put("env", env);
            if (urls.stopCheck() != null) m.put("stopCheckUrl", urls.stopCheck());
        }
        if (urls.health() != null && !urls.health().isEmpty()) m.put("healthUrl", urls.health());
        if (urls.shutdown() != null) m.put("shutdownUrl", urls.shutdown());
        if (!settings.githubRepo().isEmpty()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("repo", settings.githubRepo());
            if (!settings.githubAsset().isEmpty()) g.put("asset", settings.githubAsset());
            g.put("apply", settings.updateApply());
            m.put("github", g);
        }
        m.put("library", libraryVersion());
        return m;
    }

    /** 한 번 묻는다. 연결이 안 되면 {@link IOException} — 런처가 없다. */
    public Result registerOnce() throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(launcherUrl() + "/register")).timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json; charset=utf-8").header("User-Agent", "app-launcher-client")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body()), StandardCharsets.UTF_8)).build();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return parse(r.statusCode(), r.body());
    }

    static Result parse(int status, String body) {
        Map<String, Object> m;
        try {
            m = Json.parseObject(body);
        } catch (RuntimeException e) {
            return new Result(status, null, "bad-answer", "the launcher answered HTTP " + status, null, null, null, null, false, List.of());
        }
        List<String> warnings = new ArrayList<>();
        Json.list(m, "warnings").forEach(w -> warnings.add(String.valueOf(w)));
        Object approved = m.get("approved");
        return new Result(status, status / 100 == 2 ? Json.str(m, "result") : null, Json.str(m, "code"), Json.str(m, "message"),
                Json.str(m, "appId"), Json.str(m, "token"), Json.str(m, "apiUrl"), approved instanceof Boolean b ? b : null,
                Json.bool(m, "remote"), List.copyOf(warnings));
    }

    /**
     * 백그라운드(데몬 스레드)에서 등록한다 — 런처가 없거나(연결 안 됨) 잠시 받을 수 없으면(429 · 5xx) 간격을 늘리며 정해진 횟수까지 다시 하고,
     * 답을 받으면 {@code onAnswer} 를 한 번 부르고 끝난다. 끝내 답이 없으면 부르지 않고 끝난다. 등록하지 않을 사유가 있으면 로그만 남기고 null.
     */
    public Thread start(Consumer<Result> onAnswer) {
        String skip = skipReason();
        if (skip != null) {
            LOG.log(Level.INFO, "[app-launcher] not registering with a launcher: {0}", skip);
            return null;
        }
        Thread t = new Thread(() -> loop(onAnswer), "app-launcher-register");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * 런처가 답할 때까지 — 연결이 안 되거나 잠시 받을 수 없으면(429 · 5xx) 간격을 두 배씩 늘리며 {@link RegistrationSettings#retryAttempts()} 번까지
     * 보내고, 다 실패하면 그만둔다(런처 없이 실행되는 앱도 있다, DESIGN §9.6).
     *
     * @return 런처가 답했으면 true
     */
    boolean loop(Consumer<Result> onAnswer) {
        boolean missingLogged = false;
        List<java.time.Duration> delays = settings.retryDelays();
        for (int attempt = 0; attempt <= delays.size() && !Thread.currentThread().isInterrupted(); attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(delays.get(attempt - 1).toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            String retry = attempt < delays.size() ? "trying again in " + delays.get(attempt).toSeconds() + "s" : "giving up";
            try {
                Result r = registerOnce();
                if (r.status() == 429 || r.status() / 100 == 5) {
                    LOG.log(Level.INFO, "[app-launcher] the launcher cannot take the registration now ({0}) - {1}", new Object[] {r.message(), retry});
                } else {
                    log(r);
                    onAnswer.accept(r);
                    return true;
                }
            } catch (IOException e) {
                if (!missingLogged) {
                    LOG.log(Level.INFO, "[app-launcher] no launcher at {0} ({1}) - trying {2} more time(s), waiting {3}",
                            new Object[] {launcherUrl(), e.getClass().getSimpleName(), delays.size() - attempt, describe(delays.subList(attempt, delays.size()))});
                    missingLogged = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "[app-launcher] registration failed: {0}", e.toString());
                return false;
            }
        }
        if (!Thread.currentThread().isInterrupted()) {
            LOG.log(Level.INFO, "[app-launcher] no launcher answered after {0} attempt(s) - not registering; the app runs without a launcher"
                    + " (restart the app to try again)", settings.retryAttempts());
        }
        return false;
    }

    private static String describe(List<java.time.Duration> delays) {
        if (delays.isEmpty()) return "-";
        List<String> s = new ArrayList<>();
        for (java.time.Duration d : delays) s.add(d.toSeconds() + "s");
        return String.join(", ", s);
    }

    private void log(Result r) {
        if (r.accepted()) {
            String state = r.remote() ? "watched by the launcher on " + settings.host() + " (it can ask this app to shut down)"
                    : Boolean.FALSE.equals(r.approved()) ? "watched; the launcher starts it only after: launcher --ctl approve " + r.appId()
                    : "watched and managed by the launcher";
            LOG.log(Level.INFO, "[app-launcher] {0} as {1} at {2} - {3}", new Object[] {r.result(), r.appId(), launcherUrl(), state});
        } else if ("known".equals(r.result())) {
            LOG.log(Level.INFO, "[app-launcher] the launcher knows {0} and does not watch this process: {1}",
                    new Object[] {settings.appId(), r.message()});
        } else {
            LOG.log(Level.WARNING, "[app-launcher] the launcher refused the registration ({0} {1}): {2}",
                    new Object[] {r.status(), r.code(), r.message()});
        }
        r.warnings().forEach(w -> LOG.log(Level.WARNING, "[app-launcher] {0}", w));
    }

    // ── 이 프로세스에 대해 ────────────────────────────────────────────────────

    /** {@code java -jar <jar>} 로 실행됐으면 그 jar(작업 폴더 기준 절대 경로). 클래스 경로가 jar 하나가 아니면 비어 있다. */
    public static Optional<Path> thisJar() {
        String cp = System.getProperty("java.class.path", "");
        if (cp.isBlank() || cp.contains(java.io.File.pathSeparator) || !cp.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
            return Optional.empty();
        }
        try {
            Path p = Path.of(System.getProperty("user.dir")).resolve(cp).toAbsolutePath().normalize();
            return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
    }

    /** 앱 버전 — {@code META-INF/build-info.properties} 의 {@code build.version}, 없으면 jar 매니페스트의 {@code Implementation-Version}. */
    static Optional<String> version() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        URL bi = cl == null ? null : cl.getResource("META-INF/build-info.properties");
        if (bi != null) {
            try (InputStream in = bi.openStream()) {
                Properties p = new Properties();
                p.load(in);
                String v = p.getProperty("build.version");
                if (v != null && !v.isBlank()) return Optional.of(v.strip());
            } catch (IOException ignored) {
                // 매니페스트로
            }
        }
        Optional<Path> jar = thisJar();
        if (jar.isEmpty()) return Optional.empty();
        try (JarFile jf = new JarFile(jar.get().toFile())) {
            String v = jf.getManifest() == null ? null : jf.getManifest().getMainAttributes().getValue("Implementation-Version");
            return v == null || v.isBlank() ? Optional.empty() : Optional.of(v.strip());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String libraryVersion() {
        String v = LauncherRegistration.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
