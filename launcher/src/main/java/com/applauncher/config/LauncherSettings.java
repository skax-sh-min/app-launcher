package com.applauncher.config;

import com.applauncher.util.ConfFile;
import com.applauncher.util.Durations;
import com.applauncher.util.FilePermissions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** {@code launcher.properties} — 런처 자신의 설정. DESIGN §4.1. 파일이 없으면 기본값. */
public record LauncherSettings(
        Path home,
        String apiBind,
        int apiPort,
        Path tokenFile,
        Path appsDir,
        Path logDir,
        int logKeepDays,
        boolean stopAppsOnShutdown,
        ZoneId timeZone,
        Duration tick,
        boolean registerEnabled,
        boolean registerRemote,
        MonitorDefaults monitor) {

    public static LauncherSettings load(Path home) throws IOException {
        Path file = home.resolve("launcher.properties");
        Map<String, String> m = Files.isRegularFile(file) ? ConfFile.readConfig(file) : Map.of();
        List<String> errors = new ArrayList<>();
        String bind = m.getOrDefault("api.bind", "127.0.0.1");
        int port = 7070;
        try {
            port = Integer.parseInt(m.getOrDefault("api.port", "7070"));
            if (port < 0 || port > 65535) throw new NumberFormatException();   // 0 = 빈 포트(테스트)
        } catch (NumberFormatException e) {
            errors.add("api.port must be 0-65535");
        }
        int keep = 30;
        try {
            keep = Integer.parseInt(m.getOrDefault("log.keep-days", "30"));
            if (keep < 1) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            errors.add("log.keep-days must be a positive whole number");
        }
        String onShutdown = m.getOrDefault("on-shutdown", "leave-running");
        if (!onShutdown.equals("leave-running") && !onShutdown.equals("stop-apps")) {
            errors.add("on-shutdown must be leave-running or stop-apps");
        }
        ZoneId zone = ZoneId.systemDefault();
        String tz = m.getOrDefault("time-zone", "");
        if (!tz.isBlank()) {
            try {
                zone = ZoneId.of(tz);
            } catch (RuntimeException e) {
                errors.add("time-zone is not a zone id: " + tz);
            }
        }
        Duration tick = Duration.ofMillis(1000);
        try {
            tick = Durations.parse(m.getOrDefault("tick", "1000ms"));   // 감독 루프 주기 — 테스트가 줄인다
            if (tick.toMillis() < 10) throw new IllegalArgumentException("at least 10ms");
        } catch (IllegalArgumentException e) {
            errors.add("tick: " + e.getMessage());
        }
        // ── 앱 자동 등록 (DESIGN §9.6) ──
        boolean registerEnabled = bool(m, "register.enabled", true, errors);
        boolean registerRemote = bool(m, "register.remote", false, errors);
        Duration monitorInterval = MonitorDefaults.DEFAULT.interval();
        try {
            monitorInterval = Durations.parse(m.getOrDefault("monitor.interval", "10m"));
            if (monitorInterval.isZero()) throw new IllegalArgumentException("must be greater than 0");
        } catch (IllegalArgumentException e) {
            errors.add("monitor.interval: " + e.getMessage());
        }
        int threshold = MonitorDefaults.DEFAULT.failureThreshold();
        try {
            threshold = Integer.parseInt(m.getOrDefault("monitor.failure-threshold", "3").strip());
            if (threshold < 1 || threshold > 100) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            errors.add("monitor.failure-threshold must be a whole number 1-100");
        }
        String updateCheck = m.getOrDefault("monitor.update-check", MonitorDefaults.DEFAULT.updateCheck()).strip();
        List<String> scheduleErrors = new ArrayList<>();
        AppConfigParser.parseSchedule(updateCheck, "monitor.update-check", scheduleErrors);
        errors.addAll(scheduleErrors);
        if (!errors.isEmpty()) throw new ConfigException(errors);
        return new LauncherSettings(home, bind, port,
                home.resolve(m.getOrDefault("api.token-file", "launcher.token")).normalize(),
                home.resolve(m.getOrDefault("apps.dir", "apps")).normalize(),
                home.resolve(m.getOrDefault("log.dir", "logs")).normalize(),
                keep, onShutdown.equals("stop-apps"), zone, tick, registerEnabled, registerRemote,
                new MonitorDefaults(monitorInterval, threshold, updateCheck));
    }

    private static boolean bool(Map<String, String> m, String key, boolean def, List<String> errors) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        return switch (v.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "yes", "on" -> true;
            case "false", "no", "off" -> false;
            default -> {
                errors.add(key + " must be true or false: '" + v + "'");
                yield def;
            }
        };
    }

    /**
     * 이 PC 에서 관리 API 에 닿는 URL — 앱에 넘기는 {@code LAUNCHER_API_URL} 과 {@code --ctl} 이 쓴다. 모든 주소에서 받는 bind
     * ({@code 0.0.0.0}, {@code ::})는 루프백으로 바꾸고, IPv6 주소는 URL 에 맞게 대괄호로 싼다.
     */
    public String localApiUrl(int port) {
        String b = apiBind.strip();
        if (b.startsWith("[") && b.endsWith("]")) b = b.substring(1, b.length() - 1);
        String host = b.equals("0.0.0.0") || b.equals("::") ? "127.0.0.1" : b;
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }

    /**
     * 런처 home · {@code launcher.properties} · 앱 설정을 서비스 계정 말고도 바꿀 수 있으면 그 사유들 — 앱 설정은 명령({@code java.opts},
     * {@code cmd:} hook)을 실행하므로 다른 사용자가 고칠 수 있으면 그 사용자가 서비스 계정 권한으로 명령을 돌릴 수 있다(DESIGN §4.3). 경고용.
     */
    public List<String> permissionWarnings() {
        List<Path> paths = new ArrayList<>(List.of(home, home.resolve("launcher.properties"), appsDir));
        List<String> dirWriters = FilePermissions.othersWhoCanWrite(appsDir);
        if (Files.isDirectory(appsDir)) {
            try (Stream<Path> files = Files.list(appsDir)) {
                // 폴더에서 물려받은 것과 같으면 폴더 경고 하나로 충분하다
                files.filter(f -> f.getFileName().toString().endsWith(".properties")).sorted()
                        .filter(f -> !FilePermissions.othersWhoCanWrite(f).equals(dirWriters)).forEach(paths::add);
            } catch (IOException ignored) {
                // 목록을 못 읽으면 폴더만 본다
            }
        }
        List<String> out = new ArrayList<>();
        for (Path p : paths) {
            List<String> who = FilePermissions.othersWhoCanWrite(p);
            if (!who.isEmpty()) {
                out.add(p + " can be changed by " + String.join(", ", who) + " - app settings run commands (java.opts, cmd: hooks), "
                        + "so only the launcher's service account should write there (docs/INSTALLATION.md)");
            }
        }
        return out;
    }
}
