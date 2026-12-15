package com.applauncher.update;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.process.ProcessControl;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** hook 출력 — 출력을 물려받은 백그라운드 자식이 남아도 hook 의 결과는 hook 이 끝난 순간 정해진다. */
class HookRunnerTest {

    @TempDir
    Path tmp;

    private AppConfig app(String hook) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "a");
        m.put("home", tmp.toString().replace('\\', '/'));
        m.put("jar.path", "a.jar");
        m.put("hook.pre-update", hook);
        m.put("hook.timeout", "60s");
        return AppConfigParser.parse(m, "a", tmp).config();
    }

    @Test
    void aBackgroundChildHoldingTheOutputDoesNotFailAFinishedHook() throws Exception {
        // 약 7초 사는 자식이 hook 의 출력을 물려받는다 — 예전에는 그 자식이 끝날 때까지 출력을 기다리다 5초 뒤 실패로 보았다
        String hook = ProcessControl.WINDOWS
                ? "cmd:start /b ping -n 8 127.0.0.1 & echo hook-done"
                : "cmd:sleep 7 & echo hook-done";
        AppConfig cfg = app(hook);
        Instant t0 = Instant.now();
        HookRunner.Result r = HookRunner.run(cfg, "pre-update", cfg.hooks().preUpdate(), Map.of("id", "a"), Set.of());
        long ms = Duration.between(t0, Instant.now()).toMillis();
        assertTrue(r.ok(), r.message() + " / " + r.output());
        assertTrue(r.output().contains("hook-done"), r.output());
        assertTrue(ms < 4_000, "the hook finished at once but the result took " + ms + " ms");
        awaitNoHookOutputFiles();     // 자식이 끝나 출력 파일을 놓으면(Windows) 임시 폴더를 지울 수 있다
    }

    @Test
    void aFailingHookReportsItsExitCodeAndFirstLine() {
        AppConfig cfg = app("cmd:echo backup refused && exit 3");
        HookRunner.Result r = HookRunner.run(cfg, "pre-update", cfg.hooks().preUpdate(), Map.of("id", "a"), Set.of());
        assertFalse(r.ok());
        assertTrue(r.message().startsWith("exit code 3: backup refused"), r.message());
    }

    /** 남은 출력 파일을 지울 수 있을 때까지 기다린다 — 백그라운드 자식이 끝나야 Windows 가 놓아 준다. */
    private void awaitNoHookOutputFiles() throws Exception {
        Path dir = tmp.resolve(".launcher");
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            List<Path> left;
            try (Stream<Path> files = Files.list(dir)) {
                left = files.filter(f -> f.getFileName().toString().startsWith("hook-")).toList();
            }
            boolean all = true;
            for (Path f : left) {
                try {
                    Files.deleteIfExists(f);
                } catch (Exception e) {
                    all = false;
                }
            }
            if (all) return;
            Thread.sleep(250);
        }
    }
}
