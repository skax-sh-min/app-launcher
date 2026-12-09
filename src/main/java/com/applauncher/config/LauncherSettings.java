package com.applauncher.config;

import com.applauncher.util.ConfFile;
import com.applauncher.util.Durations;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
        Duration tick) {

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
        Duration tick = Duration.ofMillis(500);
        try {
            tick = Durations.parse(m.getOrDefault("tick", "500ms"));   // 감독 루프 주기 — 테스트가 줄인다
            if (tick.toMillis() < 10) throw new IllegalArgumentException("at least 10ms");
        } catch (IllegalArgumentException e) {
            errors.add("tick: " + e.getMessage());
        }
        if (!errors.isEmpty()) throw new ConfigException(errors);
        return new LauncherSettings(home, bind, port,
                home.resolve(m.getOrDefault("api.token-file", "launcher.token")).normalize(),
                home.resolve(m.getOrDefault("apps.dir", "apps")).normalize(),
                home.resolve(m.getOrDefault("log.dir", "logs")).normalize(),
                keep, onShutdown.equals("stop-apps"), zone, tick);
    }
}
