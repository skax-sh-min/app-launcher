package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.config.HookSpec;
import com.applauncher.process.ProcessControl;
import com.applauncher.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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

    private static Result cmd(AppConfig cfg, String name, HookSpec spec, Map<String, String> vars, Duration timeout,
                              Set<String> dropInherited) {
        String command = HookSpec.resolve(spec.command(), vars);
        List<String> argv = ProcessControl.WINDOWS ? List.of("cmd.exe", "/c", command) : List.of("/bin/sh", "-c", command);
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).directory(cfg.home().toFile());
            ProcessControl.applyEnvironment(pb.environment(), cfg, Map.of(), dropInherited);
            pb.environment().putAll(hookEnv(cfg, name, vars));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getOutputStream().close();
            CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] head = in.readNBytes(MAX_OUTPUT);
                    in.transferTo(OutputStream.nullOutputStream());          // 나머지는 버린다 — 파이프가 막히지 않게
                    return new String(head, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return Result.fail("timed out after " + timeout.toSeconds() + "s", "");
            }
            String text = out.get(5, TimeUnit.SECONDS);
            if (p.exitValue() != 0) return Result.fail("exit code " + p.exitValue() + ": " + firstLine(text), text);
            return new Result(true, "exit code 0", text);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return Result.fail(e.toString(), "");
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
        String tail = out.isEmpty() ? "" : " — output: " + out.replaceAll("[\r\n]+", " | ");
        if (r.ok()) Log.info(cfg.id(), "hook " + name + " ok (" + r.message() + ")" + tail);
        else Log.warn(cfg.id(), "hook " + name + " failed: " + r.message() + tail);
    }
}
