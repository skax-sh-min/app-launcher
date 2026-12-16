package com.applauncher.update;

import com.applauncher.app.AppLayout;
import com.applauncher.config.AppConfig;
import com.applauncher.config.HookSpec;
import com.applauncher.process.ProcessControl;
import com.applauncher.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * hook 실행 — DESIGN §8. {@code cmd:} 하나뿐이다: 셸로 실행하고(작업 폴더 home, 앱과 같은 환경 + {@code LAUNCHER_*}), 종료 코드 0 이 성공,
 * {@code hook.timeout} 을 넘기면 프로세스 트리를 강제 종료하고 실패. 출력은 로그에만 남긴다(다음 단계로 값을 넘기는 약속은 없다).
 */
public final class HookRunner {

    private static final int MAX_OUTPUT = 65_536;
    private static final int LOG_OUTPUT = 2_000;

    private HookRunner() {
    }

    public record Result(boolean ok, String message, String output) {
        static Result fail(String message, String output) {
            return new Result(false, message, output);
        }
    }

    /**
     * @param name hook 이름(pre-update / post-update / rollback) — 환경변수 {@code LAUNCHER_HOOK}
     * @param vars 치환·환경 값: {@code id}, {@code home}, {@code version}, {@code from-version}, {@code backup-dir}
     * @param dropInherited 런처 환경에서 넘기지 않을 이름 — {@link ProcessControl#applyEnvironment}
     */
    public static Result run(AppConfig cfg, String name, HookSpec spec, Map<String, String> vars, Set<String> dropInherited) {
        if (spec == null) return new Result(true, "no hook", "");
        try {
            return cmd(cfg, name, spec, vars, cfg.hooks().timeout(), dropInherited);
        } catch (RuntimeException e) {
            return Result.fail(e.toString(), "");
        }
    }

    /**
     * 출력은 파이프가 아니라 {@code .launcher/hook-<이름>-*.log} 파일로 받는다. 파이프면 hook 이 출력을 물려받은 백그라운드 자식(서비스를 띄우는
     * 스크립트 등)을 남길 때 그 자식이 끝날 때까지 닫히지 않아, 종료 코드 0 인 hook 을 실패로 보고 읽는 스레드가 묶였다. 파일은 hook 이 끝난 순간
     * 앞부분을 읽고 지운다 — 자식이 아직 쥐고 있어 못 지우면 다음 hook 이 지운다.
     */
    private static Result cmd(AppConfig cfg, String name, HookSpec spec, Map<String, String> vars, Duration timeout,
                              Set<String> dropInherited) {
        String command = HookSpec.resolve(spec.command(), vars);
        List<String> argv = ProcessControl.WINDOWS ? List.of("cmd.exe", "/c", command) : List.of("/bin/sh", "-c", command);
        Path dir = new AppLayout(cfg).metaDir();
        Path out = null;
        try {
            Files.createDirectories(dir);
            deleteLeftovers(dir);
            out = Files.createTempFile(dir, "hook-" + name + "-", ".log");
            ProcessBuilder pb = new ProcessBuilder(argv).directory(cfg.home().toFile());
            ProcessControl.applyEnvironment(pb.environment(), cfg, Map.of(), dropInherited);
            pb.environment().putAll(hookEnv(cfg, name, vars));
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(out.toFile()));
            pb.redirectInput(ProcessBuilder.Redirect.from((ProcessControl.WINDOWS ? Path.of("NUL") : Path.of("/dev/null")).toFile()));
            Process p = pb.start();
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return Result.fail("timed out after " + timeout.toSeconds() + "s", head(out));
            }
            String text = head(out);
            if (p.exitValue() != 0) return Result.fail("exit code " + p.exitValue() + ": " + firstLine(text), text);
            return new Result(true, "exit code 0", text);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return Result.fail(e.toString(), "");
        } finally {
            if (out != null) deleteQuietly(out);
        }
    }

    /** 출력 파일의 앞부분(최대 {@link #MAX_OUTPUT} 바이트). */
    private static String head(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(MAX_OUTPUT), StandardCharsets.UTF_8);
        }
    }

    /** 지난 hook 이 남긴 출력 파일 — 그때 백그라운드 자식이 쥐고 있어 못 지운 것. */
    private static void deleteLeftovers(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().matches("hook-.*\\.log")).forEach(HookRunner::deleteQuietly);
        } catch (IOException ignored) {
            // 정리는 부가 기능
        }
    }

    private static void deleteQuietly(Path f) {
        try {
            Files.deleteIfExists(f);
        } catch (IOException ignored) {
            // 아직 쓰는 중(Windows) — 다음에 지운다
        }
    }

    static Map<String, String> hookEnv(AppConfig cfg, String name, Map<String, String> vars) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("LAUNCHER_APP_ID", cfg.id());
        env.put("LAUNCHER_HOOK", name);
        env.put("LAUNCHER_FROM_VERSION", vars.getOrDefault("from-version", ""));
        env.put("LAUNCHER_TO_VERSION", vars.getOrDefault("version", ""));
        env.put("LAUNCHER_BACKUP_DIR", vars.getOrDefault("backup-dir", ""));
        return env;
    }

    private static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        String line = nl < 0 ? t : t.substring(0, nl);
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }

    /** 실행 결과를 로그에 남긴다 — 출력은 앞뒤 각 2,000자. */
    public static void log(AppConfig cfg, String name, Result r) {
        String out = r.output() == null ? "" : r.output().strip();
        if (out.length() > LOG_OUTPUT * 2) out = out.substring(0, LOG_OUTPUT) + " … " + out.substring(out.length() - LOG_OUTPUT);
        String tail = out.isEmpty() ? "" : " - output: " + out.replaceAll("[\r\n]+", " | ");
        if (r.ok()) Log.info(cfg.id(), "hook " + name + " ok (" + r.message() + ")" + tail);
        else Log.warn(cfg.id(), "hook " + name + " failed: " + r.message() + tail);
    }
}
