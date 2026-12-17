package com.applauncher.supervisor;

import com.applauncher.app.AppLayout;
import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.config.ConfigException;
import com.applauncher.config.LauncherSettings;
import com.applauncher.process.ProcessControl;
import com.applauncher.util.ConfFile;
import com.applauncher.util.Jars;
import com.applauncher.util.Json;
import com.applauncher.util.Log;
import com.applauncher.util.Networks;
import com.applauncher.util.Version;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 앱 자동 등록 — {@code POST /register} 의 판정(DESIGN §9.6). 처음 보는 앱이면 설정 파일을 만들어 앱을 더하고 그 프로세스에 붙는다. 아는
 * 자동 등록 앱이면 다시 붙는다(다시 알림). 그 밖은 바꾸지 않는다. 요청 하나씩 처리한다 — 같은 id 의 두 요청이 겹치지 않게.
 *
 * <p>같은 PC 의 앱은 {@code approved=false} 로 만든다 — 승인 전에는 감시·종료만 한다. 같은 서브넷의 다른 PC 의 앱은 {@code run.type=remote}
 * 로 만든다 — 감시와 정상 종료 요청만 한다.
 */
final class Registrar {

    /** 새 등록 상한 — 1분에 이만큼(파일을 쏟아 넣지 못하게). */
    static final int NEW_PER_MINUTE = 5;
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    /** 런처가 띄울 때 옮기지 않는 JVM 인자 — 디버거는 붙을 상대가 없으면 기동을 멈춰 세울 수 있다. */
    private static final List<String> DEBUGGER = List.of("-agentlib:jdwp", "-Xdebug", "-Xrunjdwp");

    private final AppManager manager;
    private final LauncherSettings settings;
    private final Deque<Instant> recent = new ArrayDeque<>();

    Registrar(AppManager manager, LauncherSettings settings) {
        this.manager = manager;
        this.settings = settings;
    }

    /** 요청 본문이 잘못됐다 — 400. */
    private static final class Bad extends Exception {
        Bad(String message) {
            super(message);
        }
    }

    /**
     * @param from       요청의 원격 주소
     * @param apiUrlSeen 앱이 부른 런처 주소({@code http://<그 주소>:<포트>}) — 응답의 {@code apiUrl}
     */
    synchronized OpResult register(Map<String, Object> body, InetAddress from, String apiUrlSeen) {
        if (!settings.registerEnabled()) {
            return OpResult.error(403, "register-disabled", "this launcher does not take registrations (register.enabled=false)");
        }
        Networks.Where where = Networks.classify(from);
        if (where == Networks.Where.OTHER) {
            return OpResult.error(403, "not-local", "registrations are taken only from this PC and its subnet");
        }
        if (where == Networks.Where.SAME_SUBNET && !settings.registerRemote()) {
            return OpResult.error(403, "remote-disabled", "this launcher does not take registrations from other PCs (register.remote=false)");
        }
        try {
            String id = text(body, "id");
            if (!AppConfigParser.ID.matcher(id).matches()) throw new Bad("id must match [a-z0-9][a-z0-9-]{0,39}: '" + id + "'");
            if (manager.hasConfigError(id)) {
                return OpResult.error(409, "config-error", id + " has a configuration error - fix apps/" + id + ".properties");
            }
            return where == Networks.Where.THIS_MACHINE ? local(id, body, apiUrlSeen) : remote(id, body, from, apiUrlSeen);
        } catch (Bad e) {
            return OpResult.error(400, "bad-request", e.getMessage());
        } catch (IOException e) {
            Log.warn(null, "registration failed: " + e);
            return OpResult.error(500, "io", "the launcher could not write the registration: " + e.getMessage());
        }
    }

    // ═════════════════════════ 같은 PC ═════════════════════════

    private OpResult local(String id, Map<String, Object> body, String apiUrlSeen) throws Bad, IOException {
        Path home = absolute(body, "home");
        Path jar = absolute(body, "jar");
        long pid = Json.num(body, "pid", 0);
        String version = optText(body, "version");
        Supervisor s = manager.supervisor(id);
        if (s != null) {
            AppConfig c = s.cfg;
            if (c.remote() || !samePath(c.home(), home)) {
                return OpResult.error(409, "id-taken", id + " is already registered for " + where(c) + " - use another app id");
            }
            if (s.hasProcess()) return OpResult.error(409, "already-running", id + " is already running and watched by the launcher");
            if (!c.enabled()) return known(id, id + " is disabled (enabled=false) - not watched");
            Optional<Path> runs = s.layout.runJar();
            boolean sameJar = runs.isPresent() && samePath(runs.get(), jar);
            if (!c.registration().registered()) {
                // 사람이 쓴 설정 — 런처가 띄울 jar 와 같으면 그 프로세스에 붙는다(DESIGN §9.8.2). 붙기만 하고 새로 실행하는 것이 없다.
                // 다른 jar 면 그 프로세스는 이 설정의 앱이 아니다 — 감시하지 않는다
                if (!sameJar) {
                    return known(id, id + " is set up by hand to run " + runs.map(Path::toString).orElse("(no jar)")
                            + " - this process runs another jar, so the launcher does not watch it");
                }
                if (s.busy()) return OpResult.error(409, "updating", id + " is being updated");
                return adopted(s, pid, version, apiUrlSeen, List.of());
            }
            if (!sameJar) {
                return OpResult.error(409, "jar-mismatch", "the launcher runs " + runs.map(Path::toString).orElse("(no jar)") + " for " + id
                        + " - start that jar, or start it with: launcher --ctl start " + id).with("jar", runs.map(Path::toString).orElse(null));
            }
            if (s.busy()) return OpResult.error(409, "updating", id + " is being updated");
            return adopted(s, pid, version, apiUrlSeen, List.of());
        }
        for (Supervisor o : manager.supervisors()) {
            if (!o.cfg.remote() && samePath(o.cfg.home(), home)) {
                return OpResult.error(409, "home-taken", home + " is the home of " + o.cfg.id() + " - one folder, one app");
            }
        }
        OpResult limited = rateLimit();
        if (limited != null) return limited;

        // ── 값 확인 ──
        if (!Files.isDirectory(home)) throw new Bad("home is not a folder: " + home);
        if (!Files.isRegularFile(jar)) throw new Bad("jar is not a file: " + jar);
        Jars.JarInfo info = Jars.inspect(jar);
        if (!info.readable() || info.mainClass() == null && info.startClass() == null) throw new Bad("jar cannot be run with java -jar: " + jar);
        Path javaBin = absolute(body, "javaBin");
        if (!Files.isRegularFile(javaBin)) throw new Bad("javaBin is not a file: " + javaBin);
        if (ProcessControl.adoptPid(pid).isEmpty()) throw new Bad("pid " + pid + " is not a running process on this PC");
        List<String> javaOpts = new ArrayList<>();
        for (String o : texts(body, "javaOpts")) {
            if (DEBUGGER.stream().noneMatch(o::startsWith)) javaOpts.add(o);
        }
        List<String> args = texts(body, "args");
        Map<String, String> env = new LinkedHashMap<>();
        if (body.get("env") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (k instanceof String key && v instanceof String val) env.put(key, val);
            });
        }

        // ── 설정 파일 ──
        List<String> warnings = new ArrayList<>();
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("origin", "registered");
        cfg.put("approved", "false");
        cfg.put("id", id);
        cfg.put("home", slash(home));
        cfg.put("java.bin", slash(javaBin));
        cfg.put("java.opts", joinArgs("javaOpts", javaOpts));
        cfg.put("args", joinArgs("args", args));
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (!e.getKey().matches("[A-Za-z_][A-Za-z0-9_]*")) throw new Bad("env name is not a variable name: '" + e.getKey() + "'");
            cfg.put("env." + e.getKey(), safeValue("env." + e.getKey(), e.getValue()));
        }
        cfg.put("start.on-launcher-start", "false");
        cfg.put("on-down", "pause");
        putUrl(cfg, "health.url", body, "healthUrl", null);
        putUrl(cfg, "stop-check.url", body, "stopCheckUrl", null);
        putUrl(cfg, "shutdown.url", body, "shutdownUrl", null);

        String installVersion = null;
        Map<String, Object> github = body.get("github") instanceof Map<?, ?> g ? castMap(g) : null;
        if (github != null) {
            String jarVersion = info.displayVersion();
            if (jarVersion == null || !Version.isSafeFolderName(jarVersion) || Version.parse(jarVersion).isEmpty()) {
                warnings.add("update-not-registered: version-unknown - the jar has no usable build-info or Implementation-Version");
            } else if (cfg.get("health.url") == null) {
                warnings.add("update-not-registered: no-health-url - updates need a health URL to try the new version");
            } else {
                installVersion = jarVersion;
                String jarName = versionedName(jar.getFileName().toString(), jarVersion, id);
                cfg.put("jar.name", jarName);
                githubKeys(cfg, github, jarName, warnings, true);
                if (info.buildVersion() == null) cfg.put("update.verify.build-info", "false");
            }
        }
        if (installVersion == null) cfg.put("jar.path", slash(jar));
        AppConfig config = validate(id, cfg);

        if (installVersion != null) {
            // 실행 중인 jar 를 versions/ 로 복사한다 — 지금 프로세스는 원래 자리에서 그대로 돈다(DESIGN §9.6)
            AppLayout layout = new AppLayout(config);
            if (!samePath(layout.jarOf(installVersion), jar)) layout.install(installVersion, jar, true);
            if (layout.current().isEmpty()) layout.setCurrent(installVersion);
            warnings.add("from now on start " + layout.jarOf(installVersion) + " or use: launcher --ctl start " + id
                    + " - the launcher keeps the versions in " + layout.versionsDir());
        }
        write(id, cfg, "pid " + pid);
        Supervisor added = manager.addRegistered(config, List.of());
        Log.info(id, "registered itself (pid " + pid + ", home " + home + ") - not approved yet: launcher --ctl approve " + id);
        return registered(added, pid, version, apiUrlSeen, warnings);
    }

    // ═════════════════════════ 다른 PC (같은 서브넷) ═════════════════════════

    private OpResult remote(String id, Map<String, Object> body, InetAddress from, String apiUrlSeen) throws Bad, IOException {
        String host = from.getHostAddress();
        String remoteHome = optText(body, "home");
        String version = optText(body, "version");
        Supervisor s = manager.supervisor(id);
        if (s != null) {
            AppConfig c = s.cfg;
            if (!c.remote() || !sameAddress(c.registration().remoteHost(), from) || !c.registration().remoteHome().equals(remoteHome)) {
                return OpResult.error(409, "id-taken", id + " is already registered for " + where(c) + " - use another app id");
            }
            if (!c.enabled()) return known(id, id + " is disabled (enabled=false) - not watched");
            return adopted(s, 0, version, apiUrlSeen, List.of());
        }
        for (Supervisor o : manager.supervisors()) {
            AppConfig c = o.cfg;
            if (c.remote() && sameAddress(c.registration().remoteHost(), from) && c.registration().remoteHome().equals(remoteHome)) {
                return OpResult.error(409, "home-taken", remoteHome + " on " + host + " is already registered as " + c.id());
            }
        }
        OpResult limited = rateLimit();
        if (limited != null) return limited;

        List<String> warnings = new ArrayList<>();
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("origin", "registered");
        cfg.put("id", id);
        cfg.put("run.type", "remote");
        cfg.put("home", slash(settings.home().resolve("remote").resolve(id)));
        cfg.put("remote.host", host);
        cfg.put("remote.home", safeValue("home", remoteHome));
        cfg.put("start.on-launcher-start", "false");
        cfg.put("on-down", "pause");
        putUrl(cfg, "health.url", body, "healthUrl", from);
        if (cfg.get("health.url") == null) throw new Bad("healthUrl is required - it is the only way to watch an app on another PC");
        putUrl(cfg, "shutdown.url", body, "shutdownUrl", from);
        Map<String, Object> github = body.get("github") instanceof Map<?, ?> g ? castMap(g) : null;
        if (github != null) {
            githubKeys(cfg, github, id + "-{version}.jar", warnings, false);
        }
        AppConfig config = validate(id, cfg);
        Files.createDirectories(config.home());
        write(id, cfg, "from " + host);
        Supervisor added = manager.addRegistered(config, List.of());
        Log.info(id, "registered itself from " + host + " (remote app - watched and asked to shut down only)");
        return registered(added, 0, version, apiUrlSeen, warnings);
    }

    // ═════════════════════════ 응답 ═════════════════════════

    private OpResult registered(Supervisor s, long pid, String version, String apiUrlSeen, List<String> warnings) {
        try {
            String token = manager.announce(s, pid, version);
            return answer(201, "registered", s, token, apiUrlSeen, warnings);
        } catch (IllegalStateException | IOException e) {
            // 파일은 만들어졌다 — 앱이 다시 실행되면 다시 알림으로 붙는다
            return OpResult.error(409, "not-adopted", s.cfg.id() + " was registered but could not be watched: " + e.getMessage());
        }
    }

    private OpResult adopted(Supervisor s, long pid, String version, String apiUrlSeen, List<String> warnings) {
        try {
            String token = manager.announce(s, pid, version);
            Log.info(s.cfg.id(), "announced itself again" + (pid > 0 ? " (pid " + pid + ")" : ""));
            return answer(200, "adopted", s, token, apiUrlSeen, warnings);
        } catch (IllegalStateException | IOException e) {
            return OpResult.error(409, "already-running", s.cfg.id() + ": " + e.getMessage());
        }
    }

    private static OpResult answer(int status, String result, Supervisor s, String token, String apiUrlSeen, List<String> warnings) {
        AppConfig c = s.cfg;
        OpResult r = new OpResult(status, result, result, Map.of())
                .with("result", result).with("appId", c.id()).with("token", token)
                // 앱용 API 를 쓸 수 있는 앱에만 주소를 준다 — 런처가 띄운 앱의 LAUNCHER_API_URL 과 같은 규칙
                .with("apiUrl", c.appApiOn() ? apiUrlSeen : null)
                .with("approved", c.remote() ? null : c.registration().approved())   // 원격 앱은 승인할 것이 없다
                .with("remote", c.remote())
                .with("state", s.state().lower())
                .with("warnings", warnings);
        return r;
    }

    private static OpResult known(String id, String why) {
        return new OpResult(200, "known", why, Map.of()).with("result", "known").with("appId", id).with("token", null)
                .with("warnings", List.of());
    }

    // ═════════════════════════ 도우미 ═════════════════════════

    private OpResult rateLimit() {
        Instant now = Instant.now();
        while (!recent.isEmpty() && Duration.between(recent.peekFirst(), now).compareTo(Duration.ofMinutes(1)) >= 0) recent.pollFirst();
        if (recent.size() >= NEW_PER_MINUTE) {
            return OpResult.error(429, "too-many-registrations", "at most " + NEW_PER_MINUTE + " new registrations a minute - try again later");
        }
        recent.addLast(now);
        return null;
    }

    /** 만들 설정을 기동 때와 같은 규칙으로 검증한다. 잘못되면 파일을 남기지 않고 400. */
    private AppConfig validate(String id, Map<String, String> cfg) throws Bad {
        try {
            return AppConfigParser.parse(cfg, id, settings.home(), settings.monitor()).config();
        } catch (ConfigException e) {
            throw new Bad("the registration does not make a valid app setting: " + String.join("; ", e.problems()));
        }
    }

    /** 임시 이름으로 쓰고 이름을 바꿔 확정한다. 그 사이 같은 이름의 파일이 생겼으면 덮어쓰지 않는다. */
    private void write(String id, Map<String, String> cfg, String what) throws IOException, Bad {
        Path dir = settings.appsDir();
        Files.createDirectories(dir);
        Path file = dir.resolve(id + ".properties");
        if (Files.exists(file)) throw new Bad("apps/" + id + ".properties already exists - restart the launcher to load it");
        StringBuilder sb = new StringBuilder();
        sb.append("# registered itself ").append(Instant.now().truncatedTo(ChronoUnit.SECONDS)).append(" (").append(what)
                .append(") - DESIGN 9.6\n");
        if ("false".equals(cfg.get("approved"))) {
            sb.append("# not approved yet: watched and stoppable only. Approve: launcher --ctl approve ").append(id).append('\n');
        }
        cfg.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        Path tmp = dir.resolve(id + ".properties.tmp");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        ConfFile.moveReplacing(tmp, file);
    }

    private static void githubKeys(Map<String, String> cfg, Map<String, Object> github, String defaultAsset, List<String> warnings,
                                   boolean canApply) throws Bad {
        String repo = Json.str(github, "repo");
        if (repo == null || !REPO.matcher(repo.strip()).matches()) throw new Bad("github.repo must be owner/name: '" + repo + "'");
        String asset = Json.str(github, "asset");
        asset = asset == null || asset.isBlank() ? defaultAsset : asset.strip();
        if (!asset.contains("{version}") || asset.contains("/") || asset.contains("\\")) {
            throw new Bad("github.asset must be a file name with {version}: '" + asset + "'");
        }
        String apply = Json.str(github, "apply");
        apply = apply == null || apply.isBlank() ? "manual" : apply.strip().toLowerCase(Locale.ROOT);
        if (!apply.equals("manual") && !apply.equals("auto")) throw new Bad("github.apply must be manual or auto: '" + apply + "'");
        if (!canApply && apply.equals("auto")) {
            warnings.add("update-apply-ignored: an app on another PC is never updated by the launcher - new versions are only reported");
            apply = "manual";
        }
        cfg.put("update.source", "github");
        cfg.put("update.github.repo", repo.strip());
        cfg.put("update.github.asset", asset);
        cfg.put("update.apply", apply);
    }

    /** URL 을 설정에 옮긴다. {@code host} 가 있으면(원격 앱) 호스트를 그 주소로 바꾼다 — 앱은 자기 PC 기준(127.0.0.1)으로 보낸다. */
    private static void putUrl(Map<String, String> cfg, String key, Map<String, Object> body, String field, InetAddress host) throws Bad {
        String v = optText(body, field);
        if (v.isEmpty()) return;
        URI u;
        try {
            u = URI.create(v);
            if (u.getHost() == null || !"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw new Bad(field + " must be an http(s) URL: '" + v + "'");
        }
        if (host != null) {
            String h = host.getHostAddress();
            if (h.contains(":")) h = "[" + h.replaceAll("%.*", "") + "]";
            v = u.getScheme() + "://" + h + (u.getPort() > 0 ? ":" + u.getPort() : "") + (u.getRawPath() == null ? "" : u.getRawPath())
                    + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
        }
        cfg.put(key, safeValue(field, v));
    }

    /** 실행 중인 jar 이름에서 버전 부분을 {@code {version}} 으로. 이름에 버전이 없으면 {@code <id>-{version}.jar}. */
    static String versionedName(String fileName, String version, String id) {
        int i = fileName.lastIndexOf(version);
        if (i < 0) return id + "-{version}.jar";
        return fileName.substring(0, i) + "{version}" + fileName.substring(i + version.length());
    }

    /** {@code java.opts} · {@code args} 의 나누기 규칙(공백, 큰따옴표로 묶기)으로 다시 읽히게 잇는다. 큰따옴표가 든 항목은 옮길 수 없다. */
    static String joinArgs(String field, List<String> items) throws Bad {
        List<String> out = new ArrayList<>();
        for (String a : items) {
            if (a.contains("\"")) throw new Bad(field + " item has a double quote and cannot be kept: '" + a + "'");
            safeValue(field, a);
            out.add(a.isEmpty() || a.chars().anyMatch(Character::isWhitespace) ? "\"" + a + "\"" : a);
        }
        String joined = String.join(" ", out);
        if (!AppConfigParser.split(joined).equals(items)) throw new Bad(field + " cannot be written so that it reads back the same");
        return joined;
    }

    /** 설정 파일의 한 값으로 쓸 수 있는가 — 줄바꿈, 설정 치환({@code ${...}}), 값 뒤 주석으로 읽힐 {@code " #"} 은 안 된다. */
    private static String safeValue(String field, String v) throws Bad {
        if (v.contains("\n") || v.contains("\r")) throw new Bad(field + " has a line break");
        if (v.contains("${")) throw new Bad(field + " has '${' which the setting file would substitute: '" + v + "'");
        if (v.matches("(?s).*\\s#.*") || v.startsWith("#")) throw new Bad(field + " has ' #' which the setting file reads as a comment: '" + v + "'");
        return v;
    }

    private static String text(Map<String, Object> body, String key) throws Bad {
        String v = Json.str(body, key);
        if (v == null || v.isBlank()) throw new Bad(key + " is required");
        return v.strip();
    }

    private static String optText(Map<String, Object> body, String key) {
        String v = Json.str(body, key);
        return v == null ? "" : v.strip();
    }

    private static List<String> texts(Map<String, Object> body, String key) throws Bad {
        List<String> out = new ArrayList<>();
        for (Object o : Json.list(body, key)) {
            if (!(o instanceof String s)) throw new Bad(key + " must be a list of strings");
            out.add(s);
        }
        return out;
    }

    private static Path absolute(Map<String, Object> body, String key) throws Bad {
        String v = text(body, key);
        try {
            Path p = Path.of(v);
            if (!p.isAbsolute()) throw new Bad(key + " must be an absolute path: '" + v + "'");
            return p.normalize();
        } catch (InvalidPathException e) {
            throw new Bad(key + " is not a path: '" + v + "'");
        }
    }

    private static boolean samePath(Path a, Path b) {
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    private static boolean sameAddress(String literal, InetAddress a) {
        return Networks.literal(literal).map(a::equals).orElse(false);
    }

    private static String where(AppConfig c) {
        return c.remote() ? c.registration().remoteHome() + " on " + c.registration().remoteHost() : c.home().toString();
    }

    private static String slash(Path p) {
        return p.toString().replace('\\', '/');
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }
}
