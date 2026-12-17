package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.testkit.LauncherHarness;
import com.applauncher.testkit.LauncherHarness.Res;
import com.applauncher.testkit.StubJars;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 설정 API — {@code GET}·{@code PUT /apps/{id}/config}, 재시작 필요, {@code GET /launcher} 의 기능 목록(DESIGN §9.7). */
@Tag("scenario")
class ConfigApiScenarioTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> key(Res r, String key) {
        for (Object o : (List<Object>) r.body().get("keys")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (key.equals(m.get("key"))) return m;
        }
        throw new AssertionError("no key " + key + " in " + r.body());
    }

    private static Res put(LauncherHarness h, String id, String etag, String json) throws Exception {
        return h.send("PUT", "/apps/" + id + "/config", json, "If-Match", etag, "X-Launcher-Actor", "127.0.0.1");
    }

    @Test
    void readsChangesAndAppliesSettingsAndTellsWhenARestartIsNeeded() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("app", "health.ready-delay", "200ms", "java.opts", "-Xmx64m", "x-note", "kept");
            Path file = h.home.resolve("apps/app.properties");
            Files.writeString(file, "# hand-written\n" + Files.readString(file).replace("java.opts=-Xmx64m", "java.opts=-Xmx64m   # memory"));
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("app", "running", T);

            Res g = h.get("/apps/app/config");
            assertEquals(200, g.status(), String.valueOf(g.body()));
            String etag = g.str("etag");
            assertTrue(etag.startsWith("\"sha256:"), etag);
            assertEquals("loaded", g.str("state"));
            assertEquals(true, g.body().get("applied"));
            assertTrue(g.str("text").startsWith("# hand-written"));
            assertEquals("10s", key(g, "health.interval").get("effective"));
            assertEquals("default", key(g, "health.interval").get("from"));
            assertEquals("-Xmx64m", key(g, "java.opts").get("value"));
            assertEquals(true, key(g, "x-note").get("unknown"));
            assertEquals(true, key(g, "approved").get("readOnly"));
            assertEquals(List.of(), g.body().get("restartNeeded"));

            // 거절들 — 파일은 그대로
            String before = Files.readString(file);
            assertEquals(428, h.send("PUT", "/apps/app/config", "{\"set\":{\"health.interval\":\"30s\"}}").status());
            Res stale = put(h, "app", "\"sha256:00\"", "{\"set\":{\"health.interval\":\"30s\"}}");
            assertEquals(409, stale.status());
            assertEquals("config-changed", stale.str("code"));
            assertEquals(etag, stale.str("etag"));
            assertEquals("read-only-key", put(h, "app", etag, "{\"set\":{\"home\":\"elsewhere\"}}").str("code"));
            assertEquals("read-only-key", put(h, "app", etag, "{\"remove\":[\"approved\"]}").str("code"));
            assertEquals("unknown-key", put(h, "app", etag, "{\"set\":{\"helth.interval\":\"30s\"}}").str("code"));
            assertEquals("bad-value", put(h, "app", etag, "{\"set\":{\"args\":\"a #b\"}}").str("code"));
            Res invalid = put(h, "app", etag, "{\"set\":{\"health.interval\":\"soon\"}}");
            assertEquals(400, invalid.status());
            assertEquals("invalid-config", invalid.str("code"));
            assertEquals("health.interval", ((Map<?, ?>) ((List<?>) invalid.body().get("errors")).get(0)).get("key"));
            Res dry = h.send("PUT", "/apps/app/config?dryRun=true", "{\"set\":{\"java.opts\":\"-Xmx96m\"}}", "If-Match", etag);
            assertEquals(200, dry.status(), String.valueOf(dry.body()));
            assertEquals(List.of("java.opts"), dry.body().get("restartNeeded"));
            assertEquals(before, Files.readString(file), "rejected and dry-run changes leave the file alone");
            assertFalse(Files.exists(h.home.resolve("history")));

            // 저장
            Res ok = put(h, "app", etag, "{\"set\":{\"health.interval\":\"30s\",\"java.opts\":\"-Xmx96m\"},\"remove\":[\"restart.delay\"]}");
            assertEquals(200, ok.status(), String.valueOf(ok.body()));
            assertNotEquals(etag, ok.str("etag"));
            assertEquals(List.of("java.opts"), ok.body().get("restartNeeded"));
            List<?> changed = (List<?>) ok.body().get("changed");
            assertEquals(3, changed.size(), String.valueOf(changed));
            assertEquals("next-start", ((Map<?, ?>) changed.get(1)).get("applies"));
            String after = Files.readString(file);
            assertTrue(after.startsWith("# hand-written\n"), after);
            assertTrue(after.contains("java.opts=-Xmx96m   # memory\n"), after);
            assertTrue(after.contains("x-note=kept\n") && after.contains("health.interval=30s\n") && !after.contains("restart.delay"), after);
            try (Stream<Path> hist = Files.list(h.home.resolve("history/apps/app"))) {
                List<Path> files = hist.toList();
                assertEquals(1, files.size());
                assertEquals(before, Files.readString(files.get(0)), "the previous file is kept");
            }
            assertTrue(h.consoleText().contains("config changed via the admin API (127.0.0.1): health.interval -> 30s; java.opts -Xmx64m -> -Xmx96m; -restart.delay"),
                    h.consoleText());

            Map<String, Object> d = h.app("app");
            assertEquals(List.of("java.opts"), d.get("restartNeeded"));
            assertEquals(true, ((Map<?, ?>) ((List<?>) h.get("/apps").body().get("apps")).get(0)).get("restartNeeded"));
            Res g2 = h.get("/apps/app/config");
            assertEquals("30s", key(g2, "health.interval").get("effective"));
            assertEquals(ok.str("etag"), g2.str("etag"));

            // 재시작하면 새 설정으로 뜬다
            assertEquals(202, h.post("/apps/app/restart").status());
            h.await("app", m -> "running".equals(m.get("state")) && List.of().equals(m.get("restartNeeded")), T, "to run with the new settings");

            // 파일을 직접 고치면 반영 전으로 보인다
            Files.writeString(file, Files.readString(file) + "restart.delay=1s\n");
            assertEquals(false, h.get("/apps/app/config").body().get("applied"));
        }
    }

    @Test
    void fixingAnAppWithAConfigErrorRegistersItStopped() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("base", "health.ready-delay", "100ms");
            StubJars.write(home.resolve("base-1.0.0.jar"), "1.0.0");
            Path broken = h.app("broken", "depends-on", "missing", "health.ready-delay", "100ms");
            StubJars.write(broken.resolve("broken-1.0.0.jar"), "1.0.0");
            h.start();
            assertEquals("config-error", h.state("broken"));
            assertEquals(409, h.post("/apps/broken/start").status());

            Res g = h.get("/apps/broken/config");
            assertEquals("config-error", g.str("state"));
            assertEquals("depends-on", ((Map<?, ?>) ((List<?>) g.body().get("errors")).get(0)).get("key"));

            // 순환은 거절 — base 를 broken 에 기대게 하면 broken 이 아직 오류이므로 그것도 거절
            Res baseCfg = h.get("/apps/base/config");
            assertEquals("invalid-config", put(h, "base", baseCfg.str("etag"), "{\"set\":{\"depends-on\":\"broken\"}}").str("code"));

            Res fixed = put(h, "broken", g.str("etag"), "{\"set\":{\"depends-on\":\"base\"}}");
            assertEquals(200, fixed.status(), String.valueOf(fixed.body()));
            assertEquals(true, fixed.body().get("added"));
            assertEquals("stopped", h.state("broken"));
            assertTrue(h.get("/launcher").body().get("configErrors").toString().equals("{}"));

            // 이제 base 를 broken 에 기대게 하면 순환
            Res cycle = put(h, "base", baseCfg.str("etag"), "{\"set\":{\"depends-on\":\"broken\"}}");
            assertEquals("invalid-config", cycle.str("code"));
            assertTrue(cycle.body().get("errors").toString().contains("cycle"), String.valueOf(cycle.body()));

            assertEquals(202, h.post("/apps/broken/start").status());
            h.awaitState("broken", "running", T);
            assertEquals("running", h.state("base"), "its dependency was started first");
            assertEquals(List.of("broken"), h.app("base").get("requiredBy"));
        }
    }

    @Test
    void restartNeededSurvivesALauncherRestart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.launcher("on-shutdown", "leave-running");
            Path home = h.app("app", "health.ready-delay", "100ms", "env.A", "1");
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            Res ok = put(h, "app", h.get("/apps/app/config").str("etag"), "{\"set\":{\"env.A\":\"2\"}}");
            assertEquals(List.of("env.*"), ok.body().get("restartNeeded"));
            assertTrue(h.consoleText().contains("env.A (changed)") && !h.consoleText().contains("env.A 1"), "env values are not logged");

            h.stopLauncher();
            h.start();
            Map<String, Object> m = h.awaitState("app", "running", T);
            assertEquals(pid, ((Number) m.get("pid")).longValue(), "adopted");
            assertEquals(List.of("env.*"), m.get("restartNeeded"), "the launch fingerprint is kept in the state file");
            assertEquals(202, h.post("/apps/app/stop").status());
            h.awaitState("app", "stopped", T);
            assertEquals(List.of(), h.app("app").get("restartNeeded"), "a stopped app needs no restart");
        }
    }

    @Test
    void changingTheUpdateSourceForgetsTheLastCheck() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path releases = Files.createDirectories(tmp.resolve("releases"));
            StubJars.writeWithChecksum(releases.resolve("app-1.1.0.jar"), "1.1.0", false);
            Path empty = Files.createDirectories(tmp.resolve("empty"));
            Path home = h.app("app", "env.STUB_PORT", String.valueOf(port), "health.url", "http://127.0.0.1:" + port + "/health",
                    "update.source", "folder", "update.folder.path", releases.toString().replace('\\', '/'), "update.check", "manual");
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("app", "running", T);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals("1.1.0", h.app("app").get("latestVersion"));
            assertEquals(true, h.app("app").get("updateAvailable"));

            Res ok = put(h, "app", h.get("/apps/app/config").str("etag"),
                    "{\"set\":{\"update.folder.path\":\"" + empty.toString().replace('\\', '/') + "\"}}");
            assertEquals(200, ok.status(), String.valueOf(ok.body()));
            assertEquals("now", ((Map<?, ?>) ((List<?>) ok.body().get("changed")).get(0)).get("applies"));
            // 옛 결과는 바로 지워지고, 새 소스로 다시 확인한다
            h.await("app", m -> m.get("latestVersion") == null && Boolean.FALSE.equals(m.get("updateAvailable")), T, "to forget 1.1.0");
            h.await("app", m -> ((Map<?, ?>) m.get("update")).get("checkedAt") != null, T, "to check the new source");
            assertEquals(null, h.app("app").get("latestVersion"));
        }
    }

    @Test
    void theLauncherListsItsSettingsAndFeatures() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.start();
            Map<String, Object> m = h.get("/launcher").body();
            assertEquals(List.of("config-api", "lifecycle"), m.get("features"));
            assertEquals(h.port(), ((Number) ((Map<?, ?>) m.get("api")).get("port")).intValue());
            assertEquals("10m", ((Map<?, ?>) m.get("monitor")).get("interval"));
            assertEquals(true, ((Map<?, ?>) m.get("register")).get("enabled"));
            assertEquals(404, h.get("/apps/none/config").status());
        }
    }
}
