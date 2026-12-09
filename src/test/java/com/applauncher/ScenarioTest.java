package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.testkit.LauncherHarness;
import com.applauncher.testkit.LauncherHarness.Res;
import com.applauncher.testkit.StubJars;
import com.applauncher.util.Jars;
import com.applauncher.util.Json;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 진짜 자식 프로세스(가짜 앱 jar)를 띄우는 시나리오 — DESIGN §5 · §7 · §9. */
@Tag("scenario")
class ScenarioTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;

    private static String url(int port, String path) {
        return "http://127.0.0.1:" + port + path;
    }

    // ── 실행만 하는 앱 ──

    @Test
    void runOnlyAppBecomesRunningAfterReadyDelayAndStops() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("plain", "health.ready-delay", "300ms");
            StubJars.write(home.resolve("plain-1.0.0.jar"), "1.0.0");
            h.start();
            Map<String, Object> m = h.awaitState("plain", "running", T);
            assertEquals("1.0.0", m.get("version"));
            long pid = ((Number) m.get("pid")).longValue();

            Res r = h.post("/apps/plain/stop");
            assertEquals(202, r.status());
            h.awaitState("plain", "stopped", T);
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "process must be gone");
            assertTrue(Files.isRegularFile(home.resolve("versions/1.0.0/plain-1.0.0.jar")), "bootstrap jar installed as first version");
        }
    }

    @Test
    void fixedJarPathRunsWithoutVersions() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("fixed", "jar.path", "bin/tool.jar", "health.ready-delay", "100ms");
            StubJars.write(home.resolve("bin/tool.jar"), "2.0.0");
            h.start();
            Map<String, Object> m = h.awaitState("fixed", "running", T);
            assertFalse(Files.exists(home.resolve("versions")));
            assertEquals("2.0.0", m.get("version"));
        }
    }

    // ── 크래시 ──

    @Test
    void crashLoopEndsInFailedAndManualStartRecovers() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("crashy", "env.STUB_EXIT_AFTER_MS", "100", "restart.crash-limit", "3",
                    "health.ready-delay", "5s");
            StubJars.write(home.resolve("crashy-1.0.0.jar"), "1.0.0");
            h.start();
            Map<String, Object> m = h.awaitState("crashy", "failed", T);
            assertTrue(m.get("reason").toString().contains("crashed 3 times"), m.toString());

            assertEquals(202, h.post("/apps/crashy/start").status());
            h.await("crashy", x -> List.of("starting", "restarting").contains(x.get("state")), T, "to be started again");
        }
    }

    @Test
    void cleanExitStopsWithoutRestart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("job", "env.STUB_EXIT_AFTER_MS", "200", "env.STUB_EXIT_CODE", "0", "health.ready-delay", "5s");
            StubJars.write(home.resolve("job-1.0.0.jar"), "1.0.0");
            h.start();
            h.await("job", m -> "stopped".equals(m.get("state")) && m.get("reason").toString().contains("code 0"), T,
                    "to stop after a clean exit");
            Thread.sleep(500);
            assertEquals("stopped", h.state("job"), "not restarted");
        }
    }

    // ── health ──

    @Test
    void failingHealthRestartsTheProcess() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path marker = tmp.resolve("marker.txt");
            Path sick = tmp.resolve("sick");
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "env.STUB_MARKER", marker.toString().replace('\\', '/'),
                    "env.STUB_UNHEALTHY_FILE", sick.toString().replace('\\', '/'),
                    "health.url", url(port, "/health"), "health.interval", "100ms", "health.failure-threshold", "2",
                    "shutdown.url", url(port, "/shutdown"));
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            long pid1 = ((Number) h.awaitState("svc", "running", T).get("pid")).longValue();

            Files.writeString(sick, "");
            h.await("svc", m -> !"running".equals(m.get("state")), T, "to leave running");
            Files.delete(sick);
            Map<String, Object> m = h.awaitState("svc", "running", T);
            assertNotEquals(pid1, ((Number) m.get("pid")).longValue());
            assertEquals(2, Files.readAllLines(marker).size(), "started twice");
        }
    }

    @Test
    void reportOnlyHealthPolicyMarksUnhealthy() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path sick = tmp.resolve("sick");
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "env.STUB_UNHEALTHY_FILE", sick.toString().replace('\\', '/'),
                    "health.url", url(port, "/health"), "health.interval", "100ms", "health.failure-threshold", "2",
                    "health.on-failure", "report");
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            long pid = ((Number) h.awaitState("svc", "running", T).get("pid")).longValue();
            Files.writeString(sick, "");
            assertEquals(pid, ((Number) h.awaitState("svc", "unhealthy", T).get("pid")).longValue());
            Files.delete(sick);
            h.awaitState("svc", "running", T);
        }
    }

    // ── 선후 관계 ──

    @Test
    void dependenciesStartFirstAndStopIsRefusedWithoutCascade() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int dbPort = LauncherHarness.freePort();
            Path marker = tmp.resolve("order.txt");
            String mk = marker.toString().replace('\\', '/');
            Path db = h.app("db", "env.STUB_PORT", String.valueOf(dbPort), "env.STUB_HEALTHY_AFTER_MS", "800", "env.STUB_MARKER", mk,
                    "health.url", url(dbPort, "/health"), "health.interval", "100ms", "start.on-launcher-start", "false");
            Path web = h.app("web", "depends-on", "db", "env.STUB_MARKER", mk, "health.ready-delay", "100ms",
                    "start.on-launcher-start", "false");
            StubJars.write(db.resolve("db-1.0.0.jar"), "1.0.0");
            StubJars.write(web.resolve("web-2.0.0.jar"), "2.0.0");
            h.start();

            Res r = h.post("/apps/web/start");
            assertEquals(202, r.status());
            assertEquals(List.of("db"), r.body().get("alsoStarting"));
            h.awaitState("web", "running", T);
            long until = System.currentTimeMillis() + 10_000;
            while (Files.readAllLines(marker).size() < 2 && System.currentTimeMillis() < until) Thread.sleep(50);
            List<String> lines = Files.readAllLines(marker);
            assertTrue(lines.get(0).startsWith("started 1.0.0") && lines.get(1).startsWith("started 2.0.0"), lines.toString());

            Res refused = h.post("/apps/db/stop");
            assertEquals(409, refused.status());
            assertEquals("has-running-dependents", refused.str("code"));

            assertEquals(202, h.post("/apps/db/stop?cascade=true").status());
            h.awaitState("web", "stopped", T);
            h.awaitState("db", "stopped", T);
        }
    }

    @Test
    void dependentStopsWhenDependencyGoesDownWithStopPolicy() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path db = h.app("db", "health.ready-delay", "100ms");
            Path web = h.app("web", "depends-on", "db", "depends-on.on-failure", "stop", "health.ready-delay", "100ms");
            StubJars.write(db.resolve("db-1.0.0.jar"), "1.0.0");
            StubJars.write(web.resolve("web-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("web", "running", T);
            assertEquals(202, h.post("/apps/db/restart").status());
            h.awaitState("web", "waiting", T);
            h.awaitState("web", "running", T);
        }
    }

    @Test
    void cyclesAreConfigErrorsAndOthersStillRun() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.app("a", "depends-on", "b");
            h.app("b", "depends-on", "a");
            Path ok = h.app("ok", "health.ready-delay", "100ms");
            StubJars.write(ok.resolve("ok-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("ok", "running", T);
            assertEquals("config-error", h.state("a"));
            assertEquals(409, h.post("/apps/a/start").status());
        }
    }

    // ── 업데이트 (폴더 소스) ──

    private Path folderApp(LauncherHarness h, int port, String... extra) throws Exception {
        Path drop = tmp.resolve("drop");
        Files.createDirectories(drop);
        String[] base = {"env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"), "health.interval", "100ms",
                "health.startup-timeout", "8s", "update.source", "folder", "update.folder.path", drop.toString().replace('\\', '/'),
                "update.check", "manual", "shutdown.url", url(port, "/shutdown")};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        Path home = h.app("app", all);
        StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
        return home;
    }

    @Test
    void folderUpdateIsVerifiedInstalledAndTrialled() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port);
            h.start();
            h.awaitState("app", "running", T);
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);

            Res check = h.post("/apps/app/update/check");
            assertEquals(200, check.status(), check.toString());
            @SuppressWarnings("unchecked")
            Map<String, Object> u = (Map<String, Object>) check.body().get("update");
            assertEquals("1.1.0", u.get("latest"));
            assertEquals(true, u.get("available"));

            assertEquals(400, h.post("/apps/app/update/apply?version=9.9.9").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            h.await("app", m -> "running".equals(m.get("state")) && "1.1.0".equals(m.get("version")), T, "to run 1.1.0");

            Map<String, Object> st = h.get("/apps/app/update").body();
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) st.get("lastResult");
            assertEquals("ok", result.get("status"));
            assertEquals("1.0.0", result.get("from"));
            assertEquals(false, st.get("available"));
            assertEquals("1.1.0", Files.readString(home.resolve("current.txt")).strip());
            assertFalse(Files.exists(home.resolve(".launcher/update-job.properties")));
        }
    }

    @Test
    void wrongChecksumIsRejectedAndTheAppKeepsRunning() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            folderApp(h, port);
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", true);
            // 폴더 소스는 체크섬이 맞지 않는 파일도 목록엔 올린다 — 받은 뒤 검증에서 거절된다
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            Map<String, Object> st = awaitResult(h, "rejected");
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) st.get("lastResult");
            assertTrue(result.get("reason").toString().contains("checksum-mismatch"), result.toString());
            Map<String, Object> m = h.app("app");
            assertEquals("running", m.get("state"));
            assertEquals(pid, ((Number) m.get("pid")).longValue(), "never stopped");
            assertEquals("1.0.0", m.get("version"));
        }
    }

    @Test
    void brokenVersionRollsBackAndRestoresTheDatabase() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path dbFile = tmp.resolve("app.db");
            Files.writeString(dbFile, "good data");
            String db = dbFile.toString().replace('\\', '/');
            folderApp(h, port, "env.STUB_BROKEN_VERSIONS", "1.1.0", "env.STUB_DB", db,
                    "hook.pre-update", "http:POST " + url(port, "/prepare"),
                    "hook.rollback", "builtin:restore-sqlite db=" + db + " backup=${pre-update.dbBackup}");
            h.start();
            h.awaitState("app", "running", T);
            Files.writeString(Path.of(db + "-wal"), "stale wal");
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());

            Map<String, Object> st = awaitResult(h, "rolled-back");
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) st.get("lastResult");
            assertEquals("ok", result.get("hook.rollback"), result.toString());
            assertEquals("true", result.get("hook.rollback.restored"));
            assertEquals("good data", Files.readString(dbFile), "database restored from the pre-update backup");
            assertFalse(Files.exists(Path.of(db + "-wal")), "-wal removed before restoring");
            h.await("app", m -> "running".equals(m.get("state")) && "1.0.0".equals(m.get("version")), T, "to run 1.0.0 again");
        }
    }

    @Test
    void failingPreUpdateHookChangesNothing() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            folderApp(h, port, "hook.pre-update", "http:POST " + url(port, "/no-such-path"));
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            Map<String, Object> st = awaitResult(h, "rejected");
            assertTrue(st.get("lastResult").toString().contains("pre-update-hook-failed"), st.toString());
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());
        }
    }

    private static Map<String, Object> awaitResult(LauncherHarness h, String status) throws Exception {
        long deadline = System.currentTimeMillis() + T.toMillis();
        Map<String, Object> st = null;
        while (System.currentTimeMillis() < deadline) {
            st = h.get("/apps/app/update").body();
            if (st.get("lastResult") instanceof Map<?, ?> r && status.equals(r.get("status")) && st.get("job") == null
                    && !Boolean.TRUE.equals(h.app("app").get("updating"))) {
                return st;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no " + status + " result; last=" + st + "\n" + h.consoleText());
    }

    // ── 끊긴 업데이트의 복구 (DESIGN §7.4) ──

    @Test
    void jobInterruptedBeforeTheSwitchIsDiscarded() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port);
            Files.createDirectories(home.resolve(".launcher/staging"));
            Files.writeString(home.resolve(".launcher/update-job.properties"), "version=1.1.0\nprevious=1.0.0\nstage=verified\n");
            h.start();
            h.awaitState("app", "running", T);
            Map<String, Object> st = h.get("/apps/app/update").body();
            assertTrue(st.get("lastResult").toString().contains("interrupted"), st.toString());
            assertEquals("1.0.0", h.app("app").get("version"));
            assertFalse(Files.exists(home.resolve(".launcher/update-job.properties")));
            assertFalse(Files.exists(home.resolve(".launcher/staging")));
        }
    }

    @Test
    void jobInterruptedAfterTheSwitchIsTrialledAgain() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port);
            StubJars.write(home.resolve("versions/1.0.0/app-1.0.0.jar"), "1.0.0");
            StubJars.write(home.resolve("versions/1.1.0/app-1.1.0.jar"), "1.1.0");
            Files.writeString(home.resolve("current.txt"), "1.1.0\n");
            Files.createDirectories(home.resolve(".launcher"));
            Files.writeString(home.resolve(".launcher/update-job.properties"),
                    "version=1.1.0\nprevious=1.0.0\nstage=switched\nwasRunning=true\n");
            h.start();
            Map<String, Object> st = awaitResult(h, "ok");
            assertEquals("1.1.0", ((Map<?, ?>) st.get("lastResult")).get("version"));
            h.await("app", m -> "running".equals(m.get("state")) && "1.1.0".equals(m.get("version")), T, "to run 1.1.0");
        }
    }

    // ── 앱 범위 토큰 ──

    @Test
    void appTokenOnlyReachesItsOwnUpdateEndpoints() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port);
            Path other = h.app("other", "health.ready-delay", "100ms");
            StubJars.write(other.resolve("other-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("app", "running", T);
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();

            assertEquals(200, h.call("GET", "/apps/app/update", token).status());
            assertEquals(200, h.call("POST", "/apps/app/update/check", token).status());
            assertEquals(403, h.call("POST", "/apps/app/update/apply?version=1.0.0", token).status(), "allow-apply is off");
            assertEquals(403, h.call("GET", "/apps/app", token).status());
            assertEquals(403, h.call("POST", "/apps/app/stop", token).status());
            assertEquals(401, h.call("GET", "/apps", token).status());
            assertEquals(401, h.call("GET", "/apps/other/update", token).status());
            assertEquals(401, h.call("GET", "/apps", null).status());
            // 두 번째 즉시 확인은 간격 제한
            assertEquals(429, h.post("/apps/app/update/check").status());

            // 앱은 자기 토큰과 런처 주소를 환경변수로 받는다
            String env = new String(java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url(port, "/env"))).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8);
            assertTrue(env.contains("LAUNCHER_APP_TOKEN=" + token), env);
            assertTrue(env.contains("LAUNCHER_API_URL=http://127.0.0.1:"), env);
            assertTrue(env.contains("LAUNCHER_APP_VERSION=1.0.0"), env);

            assertEquals(200, h.post("/apps/app/rotate-app-token").status());
            assertEquals(401, h.call("GET", "/apps/app/update", token).status());
        }
    }

    // ── 다시 붙기 ──

    @Test
    void newLauncherAdoptsTheRunningApp() throws Exception {
        int port = LauncherHarness.freePort();
        long pid;
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.launcher("on-shutdown", "leave-running");
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "health.interval", "100ms");
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            pid = ((Number) h.awaitState("svc", "running", T).get("pid")).longValue();
            h.stopLauncher();
            assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "app keeps running");

            h.launcher("on-shutdown", "stop-apps");
            h.start();
            Map<String, Object> m = h.awaitState("svc", "running", T);
            assertEquals(pid, ((Number) m.get("pid")).longValue(), "same process, not a new one");
            assertEquals(202, h.post("/apps/svc/stop").status());
            h.awaitState("svc", "stopped", T);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void stoppedAppStaysStoppedAcrossLauncherRestart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("svc", "health.ready-delay", "100ms");
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("svc", "running", T);
            h.post("/apps/svc/stop");
            h.awaitState("svc", "stopped", T);
            h.stopLauncher();
            h.start();
            Thread.sleep(500);
            assertEquals("stopped", h.state("svc"));
        }
    }

    @Test
    void secondLauncherOnTheSameHomeIsRefused() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.start();
            LauncherService second = new LauncherService(tmp, new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
            IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, second::start);
            assertTrue(e.getMessage().contains("already running"));
        }
    }

    // ── GitHub 소스 (로컬 서버) ──

    @Test
    void githubSourceThroughALocalApi() throws Exception {
        Path assets = tmp.resolve("assets");
        Path jar = StubJars.writeWithChecksum(assets.resolve("app-1.2.0.jar"), "1.2.0", false);
        HttpServer gh = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        int ghPort = gh.getAddress().getPort();
        String dl = "http://127.0.0.1:" + ghPort + "/me/app/releases/download/v1.2.0/";
        String release = Json.write(Map.of("tag_name", "v1.2.0", "draft", false, "prerelease", false, "body", "notes here",
                "assets", List.of(
                        Map.of("name", "app-1.2.0.jar", "state", "uploaded", "size", Files.size(jar),
                                "browser_download_url", dl + "app-1.2.0.jar"),
                        Map.of("name", "app-1.2.0.jar.sha256", "state", "uploaded",
                                "size", Files.size(assets.resolve("app-1.2.0.jar.sha256")),
                                "browser_download_url", dl + "app-1.2.0.jar.sha256"))));
        gh.createContext("/repos/me/app/releases/latest", ex -> {
            byte[] b = release.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gh.createContext("/me/app/releases/download/", ex -> {
            String name = Path.of(ex.getRequestURI().getPath()).getFileName().toString();
            byte[] b = Files.readAllBytes(assets.resolve(name));
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gh.start();
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = h.app("app", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "health.interval", "100ms", "update.source", "github", "update.github.repo", "me/app",
                    "update.github.api-base", "http://127.0.0.1:" + ghPort, "update.check", "manual");
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("app", "running", T);
            Res check = h.post("/apps/app/update/check");
            assertTrue(check.body().toString().contains("notes here"), check.toString());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.2.0").status());
            h.await("app", m -> "running".equals(m.get("state")) && "1.2.0".equals(m.get("version")), T, "to run 1.2.0");
            assertEquals(Jars.sha256(jar), Jars.sha256(home.resolve("versions/1.2.0/app-1.2.0.jar")));
        } finally {
            gh.stop(0);
        }
    }
}
