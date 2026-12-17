package com.applauncher.process;

import com.applauncher.config.AppConfig;
import com.applauncher.util.ConfFile;
import com.applauncher.util.HttpCalls;
import com.applauncher.util.Log;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** 앱 프로세스 시작·종료·다시 붙기. DESIGN §5.2–§5.4. */
public final class ProcessControl {

    public static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final DateTimeFormatter LOG_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    /** 정상 종료 요청 하나(응답 전체)의 제한 — 프로세스가 끝나기를 기다리는 {@code shutdown.timeout} 과는 따로다. */
    static final Duration SHUTDOWN_REQUEST = Duration.ofSeconds(5);
    /** 바깥에서 정상 종료 요청 하나를 기다릴 때의 한도 — {@link #SHUTDOWN_REQUEST} 와 같다. */
    public static final Duration SHUTDOWN_REQUEST_LIMIT = SHUTDOWN_REQUEST;

    private ProcessControl() {
    }

    /** 실행 명령 — {@code java [opts] -jar <jar> [args]}. */
    public static List<String> command(AppConfig cfg, Path jar) {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin(cfg));
        cmd.addAll(cfg.run().javaOpts());
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.addAll(cfg.run().args());
        return cmd;
    }

    static String javaBin(AppConfig cfg) {
        if (cfg.run().javaBin() != null) return cfg.run().javaBin().toString();
        Path p = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java");
        return p.toString();
    }

    /** 환경변수 — 런처 환경 → env-file → env.* → 런처가 넣는 값 순으로 덮는다. */
    public static Map<String, String> environment(AppConfig cfg, Map<String, String> launcherValues) throws IOException {
        Map<String, String> env = new LinkedHashMap<>();
        if (cfg.run().envFile() != null && Files.isRegularFile(cfg.run().envFile())) {
            env.putAll(ConfFile.readEnvFile(cfg.run().envFile()));
        }
        env.putAll(cfg.run().env());
        env.putAll(launcherValues);
        return env;
    }

    /**
     * 자식 프로세스(앱 · hook)의 환경을 채운다 — {@code target} 은 런처 환경의 사본({@link ProcessBuilder#environment()}). 먼저 런처만 쓰는
     * 비밀({@code dropInherited}, 예: {@code update.github.token-env} 가 가리키는 GitHub 토큰)을 빼고, 그 위에 {@link #environment} 를 덮는다.
     * 앱 설정(env-file · env.*)이 같은 이름을 직접 주면 그 값은 넘어간다. Windows 의 환경변수 이름은 대소문자를 가리지 않는다.
     */
    public static void applyEnvironment(Map<String, String> target, AppConfig cfg, Map<String, String> launcherValues,
                                        Set<String> dropInherited) throws IOException {
        target.keySet().removeIf(k -> dropInherited.stream().anyMatch(d -> WINDOWS ? d.equalsIgnoreCase(k) : d.equals(k)));
        target.putAll(environment(cfg, launcherValues));
    }

    /**
     * 시작한다. 출력은 {@code logs/stdout-<시각>.log} 로 직접 — 런처와 파이프로 잇지 않는다(런처가 죽어도 앱이 막히지 않게).
     *
     * @param dropInherited 런처 환경에서 넘기지 않을 이름 — {@link #applyEnvironment}
     */
    public static AppProcess start(AppConfig cfg, Path jar, Path logsDir, Map<String, String> launcherValues, int keepLogDays,
                                   Set<String> dropInherited) throws IOException {
        Files.createDirectories(logsDir);
        pruneLogs(logsDir, keepLogDays);
        Path log = logsDir.resolve("stdout-" + LOG_NAME.format(LocalDateTime.now()) + ".log");
        ProcessBuilder pb = new ProcessBuilder(command(cfg, jar)).directory(cfg.home().toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        pb.redirectInput(ProcessBuilder.Redirect.from(WINDOWS ? Path.of("NUL").toFile() : Path.of("/dev/null").toFile()));
        applyEnvironment(pb.environment(), cfg, launcherValues, dropInherited);
        Process p = pb.start();
        Instant started = p.info().startInstant().orElse(Instant.now());
        return new AppProcess(p.toHandle(), p, started, log);
    }

    /** 상태 파일의 pid 와 시작 시각이 지금 살아 있는 프로세스와 같으면 그 프로세스에 다시 붙는다(pid 재사용 오인 방지). */
    public static Optional<AppProcess> adopt(long pid, String startInstant, Path logFile) {
        if (pid <= 0 || startInstant == null || startInstant.isBlank()) return Optional.empty();
        Optional<ProcessHandle> h = ProcessHandle.of(pid);
        if (h.isEmpty() || !h.get().isAlive()) return Optional.empty();
        Optional<Instant> actual = h.get().info().startInstant();
        if (actual.isEmpty() || !actual.get().toString().equals(startInstant)) return Optional.empty();
        return Optional.of(new AppProcess(h.get(), null, actual.get(), logFile));
    }

    /**
     * 런처가 띄우지 않은 프로세스에 붙는다 — 자동 등록(DESIGN §9.6)이 등록 요청의 pid 로. 시작 시각은 지금 읽은 값을 기록해 두고, 다음
     * 런처 기동부터는 {@link #adopt} 가 그 값으로 pid 재사용을 가린다. 없거나 끝난 프로세스면 비어 있다.
     */
    public static Optional<AppProcess> adoptPid(long pid) {
        if (pid <= 0) return Optional.empty();
        Optional<ProcessHandle> h = ProcessHandle.of(pid);
        if (h.isEmpty() || !h.get().isAlive()) return Optional.empty();
        Optional<Instant> started = h.get().info().startInstant();
        if (started.isEmpty()) return Optional.empty();       // 시작 시각을 모르면 다음 기동에 다시 붙을 수 없다
        return Optional.of(new AppProcess(h.get(), null, started.get(), null));
    }

    /**
     * 다른 PC 의 원격 앱에 정상 종료를 요청한다 — 런처가 그 프로세스를 볼 수 없으므로 요청이 받아들여졌는지(2xx)만 안다(DESIGN §9.6).
     *
     * @return 2xx 면 null, 아니면 사유
     */
    public static String requestRemoteShutdown(AppConfig cfg, String appToken) {
        if (cfg.shutdown().url() == null) return "no shutdown.url";
        return requestShutdown(cfg.shutdown().url(), appToken, cfg.id(), "") ? null : "shutdown.url did not accept the request (see the launcher log)";
    }

    /**
     * 정상 종료를 요청하고 {@code shutdown.timeout} 을 기다린 뒤, 남아 있으면 <b>자손부터</b> 강제 종료한다.
     * Windows 에서 {@code destroy()} 는 사실상 강제 종료라 {@code shutdown.url} 이 정상 종료의 유일한 수단이다(DESIGN §5.3).
     *
     * @return 정상 종료됐으면 true, 강제 종료했으면 false
     */
    public static boolean stop(AppConfig cfg, AppProcess p, String appToken) {
        if (p == null || !p.alive()) return true;
        List<ProcessHandle> descendants = p.handle().descendants().toList();
        boolean requested = false;
        if (cfg.shutdown().url() != null) {
            requested = requestShutdown(cfg.shutdown().url(), appToken, cfg.id(), " - falling back to terminating the process");
        }
        if (!requested) {
            if (WINDOWS) Log.warn(cfg.id(), "no graceful shutdown on Windows without shutdown.url - the process is terminated");
            p.handle().destroy();
        }
        if (waitExit(p.handle(), cfg.shutdown().timeout())) {
            descendants.forEach(d -> {
                if (d.isAlive()) d.destroyForcibly();
            });
            return requested || !WINDOWS;
        }
        Log.warn(cfg.id(), "did not stop within " + cfg.shutdown().timeout().toSeconds() + "s - killing the process tree");
        kill(p);
        return false;
    }

    /** 자손까지 강제 종료. */
    public static void kill(AppProcess p) {
        if (p == null) return;
        List<ProcessHandle> all = new ArrayList<>(p.handle().descendants().toList());
        all.sort(Comparator.comparingLong(ProcessHandle::pid).reversed());
        all.forEach(ProcessHandle::destroyForcibly);
        p.handle().destroyForcibly();
        waitExit(p.handle(), Duration.ofSeconds(10));
    }

    private static boolean requestShutdown(URI url, String appToken, String app, String fallback) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(url).timeout(SHUTDOWN_REQUEST)
                    .POST(HttpRequest.BodyPublishers.noBody()).header("User-Agent", "app-launcher");
            if (appToken != null) b.header("X-Launcher-Token", appToken);
            // 응답 전체를 제한한다 — 헤더만 보내고 멈춘 앱이 정지를(그리고 감독 루프를) 붙잡지 않게
            int status = HttpCalls.send(HTTP, b.build(), HttpResponse.BodyHandlers.discarding(), SHUTDOWN_REQUEST).statusCode();
            if (status / 100 == 2) return true;
            Log.warn(app, "shutdown.url answered " + status + fallback);
        } catch (IOException | RuntimeException e) {
            Log.warn(app, "shutdown.url failed (" + e + ")" + fallback);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private static boolean waitExit(ProcessHandle h, Duration timeout) {
        try {
            h.onExit().get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return !h.isAlive();
        } catch (Exception e) {
            return !h.isAlive();
        }
    }

    private static void pruneLogs(Path dir, int keepDays) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(keepDays));
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().startsWith("stdout-")).forEach(f -> {
                try {
                    if (Files.getLastModifiedTime(f).toInstant().isBefore(cutoff)) Files.deleteIfExists(f);
                } catch (IOException ignored) {
                    // 쓰는 중인 파일 등 — 다음에
                }
            });
        } catch (IOException ignored) {
            // 정리는 부가 기능
        }
    }
}
