package com.applauncher.config;

import com.applauncher.config.AppConfig.AppApi;
import com.applauncher.config.AppConfig.Backup;
import com.applauncher.config.AppConfig.Deps;
import com.applauncher.config.AppConfig.Health;
import com.applauncher.config.AppConfig.Hooks;
import com.applauncher.config.AppConfig.OnDown;
import com.applauncher.config.AppConfig.Origin;
import com.applauncher.config.AppConfig.Registration;
import com.applauncher.config.AppConfig.OnDependencyFailure;
import com.applauncher.config.AppConfig.OnHealthFailure;
import com.applauncher.config.AppConfig.Restart;
import com.applauncher.config.AppConfig.Run;
import com.applauncher.config.AppConfig.Schedule;
import com.applauncher.config.AppConfig.Shutdown;
import com.applauncher.config.AppConfig.StopCheck;
import com.applauncher.config.AppConfig.Update;
import com.applauncher.config.AppConfig.UpdateSource;
import com.applauncher.util.Cron;
import com.applauncher.util.Durations;
import com.applauncher.util.Networks;
import com.applauncher.util.Signatures;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code apps/<id>.properties} 의 키-값을 {@link AppConfig} 로 — 형식·범위·조합을 모두 검증한다(DESIGN §4.3). 오류는 하나로 모아
 * {@link ConfigException} 으로 던지고, 모르는 키는 경고 목록으로 돌려준다(오타가 조용히 무시되지 않게).
 */
public final class AppConfigParser {

    public static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    /** 호스트 이름 또는 {@code *.도메인} — 와일드카드는 맨 앞 한 단계만. */
    private static final Pattern DOWNLOAD_HOST = Pattern.compile("(\\*\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+");

    private static final Pattern ENV_REF = Pattern.compile("\\$\\{env\\.([^}]*)}");
    /** 원격 앱(run.type=remote)에 쓸 수 없는 키 — 런처가 그 PC 에서 앱을 띄우거나 파일을 만지지 않으므로 쓸 곳이 없다(DESIGN §9.6). */
    private static final Set<String> NOT_FOR_REMOTE = Set.of("java.bin", "java.opts", "args", "jar.name", "jar.path", "env-file",
            "stop-check.url", "stop-check.interval", "stop-check.timeout", "backup.paths", "backup.keep", "backup.dir",
            "hook.pre-update", "hook.post-update", "hook.rollback", "hook.timeout",
            "depends-on", "depends-on.timeout", "depends-on.on-failure");

    private final Map<String, String> raw;
    private final String fileId;
    private final Path launcherHome;
    private final MonitorDefaults monitor;
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private String id = "";
    private Path h;
    private final Map<String, String> env = new LinkedHashMap<>();
    private final Map<String, Effective> effective = new LinkedHashMap<>();

    private AppConfigParser(Map<String, String> raw, String fileId, Path launcherHome, MonitorDefaults monitor) {
        this.raw = raw;
        this.fileId = fileId;
        this.launcherHome = launcherHome;
        this.monitor = monitor;
    }

    /**
     * @param effective 키마다 쓴 값과 출처 — 런처가 아는 키 전부와 파일의 {@code env.*}(설정 API 의 {@code GET /apps/{id}/config}, DESIGN §9.7)
     */
    public record Parsed(AppConfig config, List<String> warnings, Map<String, Effective> effective) {
    }

    /**
     * 키 하나에 쓴 값.
     *
     * @param value 쓴 값(파일의 값, 아니면 기본값). 기본값이 "없음" 이면 null
     * @param from  {@code file} · {@code default} · {@code monitor}(자동 등록 앱의 감시 기본값, {@code launcher.properties} 의 {@code monitor.*})
     */
    public record Effective(String value, String from) {
    }

    /** 자동 등록 앱이면 기본값을 {@code monitor.*} 에서 가져오는 키. */
    private static final Set<String> FROM_MONITOR = Set.of("health.interval", "health.failure-threshold", "update.check");

    /**
     * @param fileId      파일 이름에서 {@code .properties} 를 뗀 값 — {@code id} 와 같아야 한다
     * @param launcherHome 상대 경로 {@code home} 의 기준
     */
    public static Parsed parse(Map<String, String> raw, String fileId, Path launcherHome) {
        return parse(raw, fileId, launcherHome, MonitorDefaults.DEFAULT);
    }

    /** @param monitor 자동 등록 앱({@code origin=registered})의 감시 주기 기본값 — {@code launcher.properties} 의 {@code monitor.*} */
    public static Parsed parse(Map<String, String> raw, String fileId, Path launcherHome, MonitorDefaults monitor) {
        AppConfigParser p = new AppConfigParser(raw, fileId, launcherHome, monitor);
        AppConfig c = p.build();
        if (!p.errors.isEmpty()) throw new ConfigException(p.errors);
        return new Parsed(c, List.copyOf(p.warnings), p.effective());
    }

    /**
     * 검증하되 던지지 않는다 — 설정 화면이 오류가 있는 파일의 키마다 값·기본값을 보이도록(DESIGN §9.7).
     *
     * @return 오류가 없으면 {@code config} 가 있고 {@code errors} 가 비어 있다
     */
    public static Checked check(Map<String, String> raw, String fileId, Path launcherHome, MonitorDefaults monitor) {
        AppConfigParser p = new AppConfigParser(raw, fileId, launcherHome, monitor);
        AppConfig c;
        try {
            c = p.build();
        } catch (java.nio.file.InvalidPathException e) {
            // 경로로 읽히지 않는 값(Windows 의 금지 문자 등) — 설정 API 에서는 500 이 아니라 검증 오류로
            p.errors.add("invalid path: " + e.getMessage());
            c = null;
        }
        return new Checked(p.errors.isEmpty() ? c : null, List.copyOf(p.errors), List.copyOf(p.warnings), p.effective());
    }

    public record Checked(AppConfig config, List<String> errors, List<String> warnings, Map<String, Effective> effective) {
    }

    /** 키마다 쓴 값 — 조건에 따라 읽지 않은 키(예: {@code update.source=none} 의 {@code update.github.*})는 파일의 값이나 기본값 없음. */
    private Map<String, Effective> effective() {
        Map<String, Effective> out = new LinkedHashMap<>();
        boolean registered = "registered".equalsIgnoreCase(raw.getOrDefault("origin", "").strip());
        for (String k : ConfigKeys.KNOWN_ORDER) {
            Effective e = effective.get(k);
            if (e == null) {
                String v = raw.get(k);
                e = v == null || v.isBlank() ? new Effective(null, "default") : new Effective(v.strip(), "file");
            }
            if (registered && FROM_MONITOR.contains(k) && e.from().equals("default")) e = new Effective(e.value(), "monitor");
            out.put(k, e);
        }
        raw.forEach((k, v) -> {
            if (k.startsWith("env.")) out.put(k, new Effective(v.strip(), "file"));
        });
        return out;
    }

    private void note(String key, String def) {
        String v = raw.get(key);
        if (v != null && !v.isBlank()) effective.put(key, new Effective(v.strip(), "file"));
        else effective.put(key, new Effective(def == null || def.isEmpty() ? null : def, "default"));
    }

    private AppConfig build() {
        for (String k : raw.keySet()) {
            if (!ConfigKeys.KNOWN.contains(k) && !k.startsWith("env.")) warnings.add("unknown key '" + k + "' (ignored)");
        }
        id = raw.getOrDefault("id", "").strip();
        note("id", null);
        note("home", null);
        if (!ID.matcher(id).matches()) errors.add("id must match [a-z0-9][a-z0-9-]{0,39}: '" + id + "'");
        else if (!id.equals(fileId)) errors.add("id '" + id + "' must equal the file name '" + fileId + ".properties'");

        String homeText = raw.getOrDefault("home", "").strip();
        Path home = null;
        if (homeText.isEmpty()) errors.add("home is required");
        else home = launcherHome.resolve(sub(homeText, id, null)).toAbsolutePath().normalize();
        h = home == null ? launcherHome : home;
        raw.forEach((k, v) -> {
            if (!k.startsWith("env.") || k.length() <= 4) return;
            if (v.contains("${env.")) errors.add(k + ": ${env.*} cannot be used inside env.* values");
            env.put(k.substring(4), sub(v, id, h));
        });

        boolean enabled = bool("enabled", true);

        // ── 자동 등록 (DESIGN §9.6) ──
        Origin origin = enumOf("origin", "config", Origin.class);
        boolean registered = origin == Origin.REGISTERED;
        String runType = str("run.type", "java-jar");
        boolean remote = runType.equals("remote");
        if (!runType.equals("java-jar") && !remote) errors.add("run.type must be java-jar or remote: '" + runType + "'");
        String remoteHost = null;
        if (remote) {
            remoteHost = str("remote.host", "");
            if (remoteHost.isEmpty()) {
                errors.add("remote.host is required when run.type=remote");
            } else {
                Networks.Where where = Networks.classify(remoteHost);
                if (Networks.literal(remoteHost).isEmpty()) {
                    errors.add("remote.host must be an IP address (names are not resolved): '" + remoteHost + "'");
                } else if (where == Networks.Where.THIS_MACHINE) {
                    errors.add("remote.host is this machine - register it as a local app (run.type=java-jar): '" + remoteHost + "'");
                } else if (where != Networks.Where.SAME_SUBNET) {
                    errors.add("remote.host must be in a subnet of this machine - the launcher sends the app token to it: '" + remoteHost + "'");
                }
            }
            for (String k : raw.keySet()) {
                if (NOT_FOR_REMOTE.contains(k) || k.startsWith("env.")) {
                    errors.add(k + " cannot be used with run.type=remote - the launcher does not run that app");
                }
            }
        } else if (raw.containsKey("remote.host") || raw.containsKey("remote.home")) {
            warnings.add("remote.host and remote.home are ignored unless run.type=remote");
        }
        Registration registration = new Registration(origin, bool("approved", true),
                enumOf("on-down", registered || remote ? "pause" : "restart", OnDown.class), remoteHost, str("remote.home", ""));
        if (remote && registration.onDown() == OnDown.RESTART) {
            errors.add("on-down=restart cannot be used with run.type=remote - the launcher cannot start an app on another PC");
        }

        // ── 실행 ──
        String javaBinText = str("java.bin", "");
        Path javaBin = javaBinText.isEmpty() ? null : Path.of(s(javaBinText));
        String jarName = str("jar.name", "{id}-{version}.jar").replace("{id}", id);
        if (!jarName.contains("{version}")) errors.add("jar.name must contain {version}: '" + jarName + "'");
        if (jarName.contains("/") || jarName.contains("\\") || jarName.contains("..")) {
            errors.add("jar.name must be a file name, not a path: '" + jarName + "'");
        }
        String jarPathText = str("jar.path", "");
        Path jarPath = jarPathText.isEmpty() ? null : h.resolve(s(jarPathText)).normalize();
        String envFileText = str("env-file", "");
        Path envFile = envFileText.isEmpty() ? null : h.resolve(s(envFileText)).normalize();
        Run run = new Run(javaBin, split(s(str("java.opts", ""))), split(s(str("args", ""))), jarName,
                jarPath, Map.copyOf(env), envFile, bool("start.on-launcher-start", !registered));   // 자동 등록 앱은 런처 밖에서 뜬다

        // ── 선후 관계 ──
        List<String> deps = new ArrayList<>(new LinkedHashSet<>(list("depends-on")));
        for (String d : deps) {
            if (!ID.matcher(d).matches()) errors.add("depends-on has an invalid app id: '" + d + "'");
            if (d.equals(id)) errors.add("an app cannot depend on itself");
        }
        Deps dependsOn = new Deps(List.copyOf(deps), dur("depends-on.timeout", "300s"),
                enumOf("depends-on.on-failure", "ignore", OnDependencyFailure.class));

        // ── 상태 확인 ──
        URI healthUrl = httpUrl("health.url");
        // 자동 등록 앱은 감시 주기·한도를 런처 전체 설정(monitor.*)에서 — 앱 설정에 적으면 그 값
        String intervalDefault = registered ? Durations.format(monitor.interval()) : "10s";
        int thresholdDefault = registered ? monitor.failureThreshold() : 3;
        Health health = new Health(healthUrl, dur("health.ready-delay", "5s"), dur("health.startup-timeout", "180s"),
                positive("health.interval", intervalDefault), positive("health.timeout", "3s"),
                intIn("health.failure-threshold", thresholdDefault, 1, 100),
                enumOf("health.on-failure", "restart", OnHealthFailure.class));
        if (remote) {
            if (healthUrl == null) errors.add("health.url is required when run.type=remote - it is the only way to watch the app");
            else if (remoteHost != null && !sameHost(healthUrl, remoteHost)) {
                errors.add("health.url must point to remote.host " + remoteHost + ": '" + healthUrl + "'");
            }
        }

        Shutdown shutdown = new Shutdown(remote ? remoteUrl("shutdown.url", remoteHost) : loopbackUrl("shutdown.url"),
                dur("shutdown.timeout", "30s"));
        Restart restart = new Restart(dur("restart.delay", "5s"), intIn("restart.crash-limit", 5, 1, 1000),
                positive("restart.crash-window", "300s"), bool("restart.on-clean-exit", false));

        // ── 업데이트 ──
        UpdateSource source = enumOf("update.source", "none", UpdateSource.class);
        String repo = str("update.github.repo", "");
        String ghAsset = str("update.github.asset", jarName).replace("{id}", id);
        String folderAsset = str("update.folder.asset", jarName).replace("{id}", id);
        URI apiBase = null;
        Path folder = null;
        if (source == UpdateSource.GITHUB) {
            if (!REPO.matcher(repo).matches()) errors.add("update.github.repo must be owner/name: '" + repo + "'");
            if (!ghAsset.contains("{version}")) errors.add("update.github.asset must contain {version}");
            apiBase = apiBase(str("update.github.api-base", "https://api.github.com"));
        }
        if (source == UpdateSource.FOLDER) {
            String f = str("update.folder.path", "");
            if (f.isEmpty()) errors.add("update.folder.path is required when update.source=folder");
            else folder = h.resolve(s(f)).normalize();
            if (!folderAsset.contains("{version}")) errors.add("update.folder.asset must contain {version}");
        }
        Schedule check = schedule(source == UpdateSource.NONE ? "manual"
                : str("update.check", registered ? monitor.updateCheck() : "cron:0 9 * * *"));
        String apply = str("update.apply", "manual");
        if (!apply.equals("manual") && !apply.equals("auto")) errors.add("update.apply must be manual or auto: '" + apply + "'");
        if (remote && apply.equals("auto")) {
            errors.add("update.apply=auto cannot be used with run.type=remote - the launcher only reports new versions of an app on another PC");
        }
        List<String> downloadHosts = downloadHosts();
        PublicKey signatureKey = null;
        String keyFile = str("update.signature.public-key", "");
        if (!keyFile.isEmpty() && source != UpdateSource.NONE) {
            Path p = h.resolve(s(keyFile)).normalize();
            try {
                signatureKey = Signatures.readPublicKey(p);
            } catch (IOException e) {
                errors.add("update.signature.public-key: " + e.getMessage());
            }
        }
        Update update = new Update(source, repo, ghAsset, str("update.github.token-env", ""), apiBase, downloadHosts, folder,
                folderAsset, check, apply.equals("auto"), intIn("update.keep-versions", 3, 1, 100),
                bool("update.verify.build-info", true), intIn("update.max-size-mb", 1024, 1, 16384) * 1024L * 1024L, signatureKey);

        AppApi appApi = new AppApi(bool("app-api.enabled", true), bool("app-api.allow-check", true),
                bool("app-api.allow-apply", false), bool("app-api.allow-restart", false));

        StopCheck stopCheck = new StopCheck(remote ? null : loopbackUrl("stop-check.url"), positive("stop-check.interval", "10s"),
                str("stop-check.timeout", "30m").equals("0") ? Duration.ZERO : dur("stop-check.timeout", "30m"));   // 0 = 무제한
        Backup backup = remote ? new Backup(List.of(), 3, h.resolve(".launcher").resolve("backups")) : backup();

        Hooks hooks = new Hooks(hook("hook.pre-update"), hook("hook.post-update"), hook("hook.rollback"),
                positive("hook.timeout", "120s"));

        // ── 조합 규칙 ──
        if (source != UpdateSource.NONE && !remote) {
            if (jarPath != null) errors.add("jar.path cannot be used with update.source=" + source.name().toLowerCase(Locale.ROOT)
                    + " - updates install into versions/ (remove jar.path or set update.source=none)");
            if (healthUrl == null) errors.add("health.url is required when updates are enabled (the new version is trialled with it)");
        }
        if (source == UpdateSource.NONE && (hooks.preUpdate() != null || hooks.postUpdate() != null || hooks.rollback() != null)) {
            warnings.add("hooks are ignored because update.source=none");
        }
        if (source == UpdateSource.NONE && (stopCheck.url() != null || backup.enabled())) {
            warnings.add("stop-check.* and backup.* are ignored because update.source=none");
        }
        if (appApi.allowRestart() && !appApi.enabled()) {
            warnings.add("app-api.allow-restart is ignored because app-api.enabled=false");
        }
        return new AppConfig(id, enabled, home, run, health, shutdown, restart, dependsOn, update, appApi, stopCheck, backup, hooks,
                registration);
    }

    /**
     * {@code backup.paths} — 쉼표로 나눈 여러 경로(앞뒤 공백 무시, 빈 항목 무시, 같은 경로는 한 번). home 기준 상대 경로 또는 절대 경로.
     * 런처가 쓰는 폴더({@code versions/}, {@code .launcher/}, {@code logs/}, {@code backup.dir})와 겹치거나 서로를 포함하면 오류. DESIGN §7.4.
     */
    private Backup backup() {
        String dirText = str("backup.dir", "");
        Path dir = dirText.isEmpty() ? h.resolve(".launcher").resolve("backups") : h.resolve(s(dirText)).toAbsolutePath().normalize();
        List<Path> paths = new ArrayList<>();
        for (String item : str("backup.paths", "").split(",")) {
            if (item.isBlank()) continue;
            Path p;
            try {
                p = h.resolve(s(item.strip())).toAbsolutePath().normalize();
            } catch (java.nio.file.InvalidPathException e) {
                errors.add("backup.paths has an invalid path: '" + item.strip() + "'");
                continue;
            }
            if (!paths.contains(p)) paths.add(p);
        }
        Map<String, Path> reserved = new LinkedHashMap<>();
        reserved.put("versions/", h.resolve("versions"));
        reserved.put(".launcher/", h.resolve(".launcher"));
        reserved.put("logs/", h.resolve("logs"));
        reserved.put("backup.dir", dir);
        for (Path p : paths) {
            if (p.getParent() == null) errors.add("backup.paths cannot be a drive root: " + p);
            reserved.forEach((name, r) -> {
                if (p.startsWith(r) || r.startsWith(p)) errors.add("backup.paths entry " + p + " overlaps " + name + " (" + r + ")");
            });
        }
        for (int i = 0; i < paths.size(); i++) {
            for (int j = i + 1; j < paths.size(); j++) {
                Path a = paths.get(i);
                Path b = paths.get(j);
                if (a.startsWith(b) || b.startsWith(a)) errors.add("backup.paths entries overlap: " + a + " and " + b);
            }
        }
        return new Backup(List.copyOf(paths), intIn("backup.keep", 3, 1, 100), dir);
    }

    // ── 값 읽기 ──

    private String str(String key, String def) {
        note(key, def);
        String v = raw.get(key);
        return v == null || v.isBlank() ? def : v.strip();
    }

    private boolean bool(String key, boolean def) {
        note(key, String.valueOf(def));
        String v = raw.get(key);
        if (v == null || v.isBlank()) return def;
        return switch (v.strip().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on" -> true;
            case "false", "no", "off" -> false;
            default -> {
                errors.add(key + " must be true or false: '" + v + "'");
                yield def;
            }
        };
    }

    private Duration dur(String key, String def) {
        try {
            return Durations.parse(str(key, def));
        } catch (IllegalArgumentException e) {
            errors.add(key + ": " + e.getMessage());
            return Durations.parse(def);
        }
    }

    private Duration positive(String key, String def) {
        Duration d = dur(key, def);
        if (d.isZero()) {
            errors.add(key + " must be greater than 0");
            return Durations.parse(def);
        }
        return d;
    }

    private int intIn(String key, int def, int min, int max) {
        note(key, String.valueOf(def));
        String v = raw.get(key);
        if (v == null || v.isBlank()) return def;
        try {
            int n = Integer.parseInt(v.strip());
            if (n < min || n > max) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            errors.add(key + " must be a whole number " + min + "-" + max + ": '" + v + "'");
            return def;
        }
    }

    private <E extends Enum<E>> E enumOf(String key, String def, Class<E> type) {
        String v = str(key, def);
        try {
            return Enum.valueOf(type, v.toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            List<String> names = new ArrayList<>();
            for (E c : type.getEnumConstants()) names.add(c.name().toLowerCase(Locale.ROOT));
            errors.add(key + " must be one of " + names + ": '" + v + "'");
            return Enum.valueOf(type, def.toUpperCase(Locale.ROOT));
        }
    }

    /** GitHub 내려받기가 리다이렉트되어 갈 수 있는 호스트. 기본은 GitHub 의 내려받기 주소와 파일 저장소. */
    private List<String> downloadHosts() {
        List<String> out = new ArrayList<>();
        String raw = str("update.github.download-hosts", "github.com,*.githubusercontent.com");
        for (String host : raw.split(",")) {
            String name = host.strip().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            if (!DOWNLOAD_HOST.matcher(name).matches()) {
                errors.add("update.github.download-hosts: '" + host.strip() + "' is not a host name or *.domain");
                continue;
            }
            out.add(name);
        }
        return List.copyOf(out);
    }

    private List<String> list(String key) {
        List<String> out = new ArrayList<>();
        for (String s : str(key, "").split(",")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }

    private URI httpUrl(String key) {
        String v = str(key, "");
        if (v.isEmpty()) return null;
        try {
            URI u = URI.create(s(v));
            if (u.getHost() == null || (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return u;
        } catch (IllegalArgumentException e) {
            errors.add(key + " must be an http(s) URL: '" + v + "'");
            return null;
        }
    }

    /**
     * 앱 토큰({@code X-Launcher-Token})을 싣고 부르는 주소 — 이 PC(루프백)만 받는다. 런처는 평문 HTTP 로 부르므로 다른 기계를 가리키면 토큰이
     * 네트워크로 나간다(DESIGN §7.6).
     */
    private URI loopbackUrl(String key) {
        URI u = httpUrl(key);
        if (u != null && !isLoopback(u.getHost())) {
            errors.add(key + " must point to this machine (127.0.0.1, [::1] or localhost) - the launcher sends the app token to it: '"
                    + str(key, "") + "'");
            return null;
        }
        return u;
    }

    /**
     * 원격 앱의 정상 종료 주소 — 호스트가 {@code remote.host} 여야 한다. 앱 토큰이 내부망을 평문으로 지나므로 그 앱의 PC 말고 다른 곳으로 가지
     * 않게 한다(DESIGN §4.3 의 예외, §9.6).
     */
    private URI remoteUrl(String key, String remoteHost) {
        URI u = httpUrl(key);
        if (u != null && remoteHost != null && !sameHost(u, remoteHost)) {
            errors.add(key + " must point to remote.host " + remoteHost + " - the launcher sends the app token to it: '" + str(key, "") + "'");
            return null;
        }
        return u;
    }

    private static boolean sameHost(URI u, String host) {
        var a = Networks.literal(u.getHost());
        var b = Networks.literal(host);
        return a.isPresent() && b.isPresent() && a.get().equals(b.get());
    }

    private URI apiBase(String v) {
        try {
            URI u = URI.create(v.endsWith("/") ? v.substring(0, v.length() - 1) : v);
            if ("https".equals(u.getScheme()) && u.getHost() != null) return u;
            if ("http".equals(u.getScheme()) && isLoopback(u.getHost())) return u;   // 테스트용 로컬 서버
            errors.add("update.github.api-base must be https (http only for loopback): '" + v + "'");
        } catch (IllegalArgumentException e) {
            errors.add("update.github.api-base is not a URL: '" + v + "'");
        }
        return null;
    }

    /**
     * IP 리터럴의 루프백이거나 {@code localhost}. 이름은 해석하지 않는다 — DNS 가 무엇을 돌려주든 이름은 루프백이 아니다. 리터럴인지부터 보고 나서
     * 풀므로 이름으로 DNS 를 묻지 않는다(IPv4 는 숫자와 점, IPv6 는 콜론이 있는 16진수).
     */
    public static boolean isLoopback(String host) {
        if (host == null) return false;
        if (host.equalsIgnoreCase("localhost")) return true;
        boolean literal = host.matches("[0-9.]+") || (host.contains(":") && host.matches("[0-9a-fA-F.:\\[\\]]+"));
        if (!literal) return false;
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private Schedule schedule(String v) {
        return parseSchedule(v, "update.check", errors);
    }

    /** {@code manual} · {@code interval:<기간>}(1m 이상) · {@code cron:<5 필드>}. 잘못되면 {@code errors} 에 더하고 manual. */
    static Schedule parseSchedule(String v, String key, List<String> errors) {
        if (v.equals("manual")) return Schedule.MANUAL;
        if (v.startsWith("interval:")) {
            try {
                Duration d = Durations.parse(v.substring(9));
                if (d.compareTo(Duration.ofMinutes(1)) < 0) throw new IllegalArgumentException("at least 1m");
                return new Schedule("interval", d, null);
            } catch (IllegalArgumentException e) {
                errors.add(key + " interval: " + e.getMessage());
                return Schedule.MANUAL;
            }
        }
        if (v.startsWith("cron:")) {
            try {
                Cron.parse(v.substring(5));
                return new Schedule("cron", null, v.substring(5).strip());
            } catch (IllegalArgumentException e) {
                errors.add(key + " cron: " + e.getMessage());
                return Schedule.MANUAL;
            }
        }
        errors.add(key + " must be manual, interval:<duration> or cron:<5 fields>: '" + v + "'");
        return Schedule.MANUAL;
    }

    private HookSpec hook(String key) {
        note(key, null);
        try {
            String v = raw.get(key);
            return HookSpec.parse(v == null ? null : s(v));
        } catch (IllegalArgumentException e) {
            errors.add(key + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * 설정 시점의 치환 — {@code ${id}}, {@code ${home}}, {@code ${env.<키>}}(같은 파일의 {@code env.<키>} 값. {@code env-file} 은 읽지 않는다 —
     * 데이터 위치 같은 값의 출처를 런처 설정 파일 하나로 두려고). 모르는 {@code ${env.X}} 는 오류. 나머지 {@code ${...}} 는 실행 때(hook).
     */
    private String s(String v) {
        String out = sub(v, id, h);
        if (!out.contains("${env.")) return out;
        java.util.regex.Matcher m = ENV_REF.matcher(out);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String val = env.get(m.group(1));
            if (val == null) {
                errors.add("${env." + m.group(1) + "} has no env." + m.group(1) + " in this file");
                val = "";
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String sub(String v, String id, Path home) {
        String out = v.replace("${id}", id);
        if (home != null) out = out.replace("${home}", home.toString().replace('\\', '/'));
        return out;
    }

    /** 공백으로 나누되 큰따옴표 안은 한 덩어리 — {@code java.opts} · {@code args} · builtin 매개변수. */
    public static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                quoted = !quoted;
                any = true;
            } else if (Character.isWhitespace(c) && !quoted) {
                if (any) out.add(cur.toString());
                cur.setLength(0);
                any = false;
            } else {
                cur.append(c);
                any = true;
            }
        }
        if (any) out.add(cur.toString());
        return out;
    }
}
