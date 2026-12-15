package com.applauncher.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.update.HookRunner;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 보안: 런처만 쓰는 비밀(업데이트 토큰 변수)은 앱 · hook 에 물려주지 않는다. 앱 설정으로 직접 준 값은 넘어간다. */
class EnvironmentTest {

    @TempDir
    Path tmp;

    private AppConfig app(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "a");
        m.put("home", tmp.toString().replace('\\', '/'));
        m.put("jar.path", "a.jar");
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return AppConfigParser.parse(m, "a", tmp).config();
    }

    @Test
    void droppedNamesLeaveTheInheritedEnvironmentButConfiguredValuesStay() throws Exception {
        Map<String, String> inherited = new HashMap<>(Map.of("GH_UPDATE_TOKEN", "secret", "KEEP", "1"));
        ProcessControl.applyEnvironment(inherited, app(), Map.of("LAUNCHER_APP_ID", "a"), Set.of("GH_UPDATE_TOKEN"));
        assertFalse(inherited.containsKey("GH_UPDATE_TOKEN"));
        assertEquals("1", inherited.get("KEEP"));
        assertEquals("a", inherited.get("LAUNCHER_APP_ID"));

        Map<String, String> configured = new HashMap<>(Map.of("GH_UPDATE_TOKEN", "secret"));
        ProcessControl.applyEnvironment(configured, app("env.GH_UPDATE_TOKEN", "the-app-s-own"), Map.of(), Set.of("GH_UPDATE_TOKEN"));
        assertEquals("the-app-s-own", configured.get("GH_UPDATE_TOKEN"), "an explicit env.* value is the app's own choice");

        if (ProcessControl.WINDOWS) {
            Map<String, String> other = new HashMap<>(Map.of("Gh_Update_Token", "secret"));
            ProcessControl.applyEnvironment(other, app(), Map.of(), Set.of("GH_UPDATE_TOKEN"));
            assertTrue(other.isEmpty(), "Windows variable names ignore case: " + other);
        }
    }

    @Test
    void aHookDoesNotSeeADroppedLauncherVariable() {
        // 테스트 JVM 이 이미 가진 변수 하나를 "업데이트 토큰" 으로 삼는다 — 셸이 쓰는 변수와 echo 를 깨는 값은 피한다
        Set<String> needed = Set.of("PATH", "PATHEXT", "SYSTEMROOT", "COMSPEC", "WINDIR", "TEMP", "TMP", "HOME", "SHELL");
        Optional<Map.Entry<String, String>> pick = System.getenv().entrySet().stream()
                .filter(e -> e.getKey().matches("[A-Za-z_][A-Za-z0-9_]{2,}") && !needed.contains(e.getKey().toUpperCase()))
                .filter(e -> e.getValue().matches("[A-Za-z0-9_.:\\\\/ -]{1,80}"))
                .findFirst();
        assumeTrue(pick.isPresent(), "no plain environment variable to borrow");
        String name = pick.get().getKey();
        String value = pick.get().getValue();
        String echo = ProcessControl.WINDOWS ? "cmd:echo [%" + name + "%]" : "cmd:echo \"[$" + name + "]\"";
        AppConfig cfg = app("hook.pre-update", echo);
        Map<String, String> vars = Map.of("id", "a", "version", "1.0.0");

        HookRunner.Result kept = HookRunner.run(cfg, "pre-update", cfg.hooks().preUpdate(), vars, Set.of());
        assertTrue(kept.ok(), kept.message());
        assertTrue(kept.output().contains("[" + value + "]"), kept.output());

        HookRunner.Result dropped = HookRunner.run(cfg, "pre-update", cfg.hooks().preUpdate(), vars, Set.of(name));
        assertTrue(dropped.ok(), dropped.message());
        assertFalse(dropped.output().contains("[" + value + "]"), dropped.output());
    }
}
