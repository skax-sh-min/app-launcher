package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.config.HookSpec;
import com.applauncher.process.ProcessControl;
import com.applauncher.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * hook 실행 — DESIGN §8. 결과의 {@code outputs} 는 {@code key=value} 줄에서 읽은 값이고, 뒤 hook 이 {@code ${pre-update.<키>}} 로 쓴다.
 * {@code http:} hook 에는 앱 범위 토큰을 {@code X-Launcher-Token} 헤더로 실어, 앱이 런처의 요청인지 확인할 수 있게 한다.
 */
public final class HookRunner {

    private static final Pattern OUTPUT_LINE = Pattern.compile("([A-Za-z0-9_.-]{1,64})=(.*)");
    private static final int MAX_OUTPUT = 65_536;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private HookRunner() {
    }

    public record Result(boolean ok, Map<String, String> outputs, String message) {
        static Result fail(String message) {
            return new Result(false, Map.of(), message);
        }
    }

    /**
     * @param name     hook 이름(pre-update / post-update / rollback) — 환경변수 {@code LAUNCHER_HOOK}
     * @param vars     치환 값: {@code id}, {@code home}, {@code version}, {@code from-version}, {@code pre-update.<키>}
     */
    public static Result run(AppConfig cfg, String name, HookSpec spec, Map<String, String> vars, String appToken) {
        if (spec == null) return new Result(true, Map.of(), "no hook");
        Duration timeout = cfg.hooks().timeout();
        try {
            return switch (spec.kind()) {
                case HTTP -> http(spec, vars, appToken, timeout);
                case CMD -> cmd(cfg, name, spec, vars, timeout);
                case BUILTIN -> builtin(spec, vars);
            };
        } catch (RuntimeException e) {
            return Result.fail(e.toString());
        }
    }

    private static Result http(HookSpec spec, Map<String, String> vars, String appToken, Duration timeout) {
        String url = HookSpec.resolve(spec.target(), vars);
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .method(spec.method(), HttpRequest.BodyPublishers.noBody()).header("User-Agent", "app-launcher");
            if (appToken != null) b.header("X-Launcher-Token", appToken);
            HttpResponse<InputStream> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            String body;
            try (InputStream in = res.body()) {
                body = new String(in.readNBytes(MAX_OUTPUT), StandardCharsets.UTF_8);
            }
            if (res.statusCode() / 100 != 2) return Result.fail("answered " + res.statusCode() + ": " + firstLine(body));
            return new Result(true, outputs(body), "answered " + res.statusCode());
        } catch (IOException | IllegalArgumentException e) {
            return Result.fail(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.fail("interrupted");
        }
    }

    private static Result cmd(AppConfig cfg, String name, HookSpec spec, Map<String, String> vars, Duration timeout) {
        String command = HookSpec.resolve(spec.target(), vars);
        List<String> argv = ProcessControl.WINDOWS ? List.of("cmd.exe", "/c", command) : List.of("/bin/sh", "-c", command);
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).directory(cfg.home().toFile());
            pb.environment().putAll(ProcessControl.environment(cfg, Map.of()));
            pb.environment().putAll(hookEnv(cfg, name, vars));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getOutputStream().close();
            CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] head = in.readNBytes(MAX_OUTPUT);
                    in.transferTo(OutputStreamSink.INSTANCE);          // 나머지는 버린다 — 파이프가 막히지 않게
                    return new String(head, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return Result.fail("timed out after " + timeout.toSeconds() + "s");
            }
            String text = out.get(5, TimeUnit.SECONDS);
            if (p.exitValue() != 0) return Result.fail("exit code " + p.exitValue() + ": " + firstLine(text));
            return new Result(true, outputs(text), "exit code 0");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return Result.fail(e.toString());
        }
    }

    static Map<String, String> hookEnv(AppConfig cfg, String name, Map<String, String> vars) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("LAUNCHER_APP_ID", cfg.id());
        env.put("LAUNCHER_HOOK", name);
        env.put("LAUNCHER_FROM_VERSION", vars.getOrDefault("from-version", ""));
        env.put("LAUNCHER_TO_VERSION", vars.getOrDefault("version", ""));
        vars.forEach((k, v) -> {
            if (k.startsWith("pre-update.")) {
                env.put("LAUNCHER_PRE_UPDATE_" + k.substring(11).toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_"), v);
            }
        });
        return env;
    }

    /** {@code builtin:restore-sqlite db=<파일> backup=<파일>} — 백업이 없으면 아무것도 하지 않고 성공(복원 안 함). */
    private static Result builtin(HookSpec spec, Map<String, String> vars) {
        if (!spec.builtin().equals("restore-sqlite")) return Result.fail("unknown builtin " + spec.builtin());
        String db = HookSpec.resolve(spec.params().getOrDefault("db", ""), vars);
        String backup = HookSpec.resolve(spec.params().getOrDefault("backup", ""), vars);
        if (db.isBlank()) return Result.fail("restore-sqlite needs db=");
        if (backup.isBlank() || !Files.isRegularFile(Path.of(backup))) {
            return new Result(true, Map.of("restored", "false"), "no backup recorded — database left as it is");
        }
        Path d = Path.of(db);
        try {
            // -wal/-shm 이 남으면 SQLite 가 새 버전의 WAL 을 복원본 위에 재생한다 — 먼저 지운다
            Files.deleteIfExists(d.resolveSibling(d.getFileName() + "-wal"));
            Files.deleteIfExists(d.resolveSibling(d.getFileName() + "-shm"));
            Files.copy(Path.of(backup), d, StandardCopyOption.REPLACE_EXISTING);
            return new Result(true, Map.of("restored", "true"), "database restored from " + backup);
        } catch (IOException e) {
            return Result.fail("could not restore " + db + ": " + e);
        }
    }

    /** {@code key=value} 줄만 읽는다. */
    public static Map<String, String> outputs(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            var m = OUTPUT_LINE.matcher(line.strip());
            if (m.matches()) out.put(m.group(1), m.group(2).strip());
        }
        return out;
    }

    private static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        String line = nl < 0 ? t : t.substring(0, nl);
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }

    /** 실행 결과를 로그에 남긴다. */
    public static void log(AppConfig cfg, String name, Result r) {
        if (r.ok()) Log.info(cfg.id(), "hook " + name + " ok (" + r.message() + ")");
        else Log.warn(cfg.id(), "hook " + name + " failed: " + r.message());
    }

    /** 출력의 나머지를 버리는 곳. */
    private static final class OutputStreamSink extends java.io.OutputStream {
        static final OutputStreamSink INSTANCE = new OutputStreamSink();

        @Override
        public void write(int b) {
        }

        @Override
        public void write(byte[] b, int off, int len) {
        }
    }
}
