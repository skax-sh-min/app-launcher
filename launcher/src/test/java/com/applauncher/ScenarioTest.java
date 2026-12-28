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
    void firstInstallSkipsJarNamesThatAreNotVersions() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("plain", "health.ready-delay", "300ms");
            StubJars.write(home.resolve("plain-1.0.0.jar"), "1.0.0");
            // 폴더 이름으로는 안전하지만 버전으로 읽히지 않는 이름들 — 숫자 10자리, 너무 긴 꼬리표
            StubJars.write(home.resolve("plain-1234567890.1.jar"), "9.9.9");
            StubJars.write(home.resolve("plain-2.0.0-" + "q".repeat(41) + ".jar"), "9.9.9");
            h.start();
            Map<String, Object> m = h.awaitState("plain", "running", T);
            assertEquals("1.0.0", m.get("version"));
        }
    }

    @Test
    void aSlowHealthCheckDoesNotHoldUpAStop() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path slow = tmp.resolve("slow-health");
            Path home = h.app("app", "env.STUB_PORT", String.valueOf(port), "env.STUB_SLOW_HEALTH_FILE", slow.toString().replace('\\', '/'),
                    "health.url", url(port, "/health"), "health.interval", "100ms", "health.timeout", "6s",
                    "shutdown.url", url(port, "/shutdown"));
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("app", "running", T);
            Files.writeString(slow, "4000");      // 다음 health 는 4초 뒤에야 답한다
            Thread.sleep(400);                    // 그 요청이 나가 있을 때
            long t0 = System.nanoTime();
            assertEquals(202, h.post("/apps/app/stop").status());
            h.awaitState("app", "stopped", T);
            long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
            assertTrue(ms < 2500, "stop took " + ms + "ms — it waited for the health check");
        }
    }

    @Test
    void healthKeepsItsIntervalWhileAnUpdateWaitsForStopCheck() throws Exception {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        int port = LauncherHarness.freePort();
        HttpServer health = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        health.createContext("/health", ex -> {
            hits.incrementAndGet();
            // 앱의 /health 를 그대로 옮긴다 — 앱이 없을 때 200 이면 런처는 "이미 떠 있다" 로 보고 띄우지 않는다(DESIGN §9.8.2)
            int status;
            try {
                status = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(url(port, "/health"))).timeout(Duration.ofSeconds(2)).build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            } catch (java.io.IOException | InterruptedException e) {
                status = 503;
            }
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        health.start();
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path busy = tmp.resolve("busy");
            Files.writeString(busy, "indexing");
            // health 는 시험 쪽 서버가 받아 센다 — 앱은 정지 확인에 계속 "바쁨" 으로 답한다
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'), "stop-check.url", url(port, "/stop-check"),
                    "health.url", "http://127.0.0.1:" + health.getAddress().getPort() + "/health", "health.interval", "1s");
            h.start();
            h.awaitState("app", "running", T);
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            awaitJob(h, "waiting-stop");
            int before = hits.get();
            Thread.sleep(4000);
            int during = hits.get() - before;
            assertTrue(during >= 2 && during <= 6, during + " health requests in 4s with health.interval=1s (tick 50ms)");
        } finally {
            health.stop(0);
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
            long pid = ((Number) h.awaitState("web", "running", T).get("pid")).longValue();
            assertEquals(202, h.post("/apps/db/restart").status());
            // web 은 db 가 내려간 동안 멈췄다(WAITING) 다시 뜬다. db 가 web 의 정지보다 먼저 돌아오면 WAITING 은 수십 ms 뿐이라
            // 그 상태를 폴링으로 잡지 않고, 새 pid 와 기록된 전이로 본다
            h.await("web", m -> "running".equals(m.get("state")) && m.get("pid") != null && ((Number) m.get("pid")).longValue() != pid,
                    T, "to run again with a new pid");
            assertTrue(h.consoleText().contains("[web] running -> waiting (dependency db is down)"), h.consoleText());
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
    void brokenVersionRollsBackAndRestoresTheBackedUpData() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path data = tmp.resolve("app-data");
            Files.createDirectories(data);
            Files.writeString(data.resolve("app.db"), "good data");
            Files.writeString(data.resolve("old.txt"), "keep me");
            Path other = tmp.resolve("app-extra.txt");
            Files.writeString(other, "extra");
            String d = data.toString().replace('\\', '/');
            Path home = folderApp(h, port, "env.STUB_BROKEN_VERSIONS", "1.1.0", "env.STUB_DATA_DIR", d,
                    "backup.paths", d + ", " + other.toString().replace('\\', '/'));
            h.start();
            h.awaitState("app", "running", T);
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());

            Map<String, Object> st = awaitResult(h, "rolled-back");
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) st.get("lastResult");
            assertEquals("ok", result.get("restore"), result.toString());
            Path backup = Path.of(result.get("backup").toString());
            assertTrue(backup.startsWith(home.resolve(".launcher/backups")), backup.toString());
            assertEquals("good data", Files.readString(data.resolve("app.db")), "restored from the backup taken after the stop");
            assertEquals("keep me", Files.readString(data.resolve("old.txt")), "a file the new version deleted is back");
            assertFalse(Files.exists(data.resolve("new.txt")), "a file the new version created is gone");
            assertFalse(Files.exists(data.resolve("app.db-wal")), "the new version's -wal must not stay next to the restored db");
            assertEquals("extra", Files.readString(other));
            assertEquals("broken by 1.1.0", Files.readString(backup.resolve("rejected/0/app-data/app.db")), "new data kept aside");
            h.await("app", m -> "running".equals(m.get("state")) && "1.0.0".equals(m.get("version")), T, "to run 1.0.0 again");
        }
    }

    @Test
    void successfulUpdateKeepsTheBackupAndPrunesOldOnes() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path data = tmp.resolve("app-data");
            Files.createDirectories(data);
            Files.writeString(data.resolve("app.db"), "v1 data");
            Path home = folderApp(h, port, "backup.paths", data.toString().replace('\\', '/'), "backup.keep", "1");
            Files.createDirectories(home.resolve(".launcher/backups/0.9.0-20200101000000"));
            Files.writeString(home.resolve(".launcher/backups/0.9.0-20200101000000/manifest.properties"),
                    "createdAt=2020-01-01T00:00:00Z\ncount=0\n");
            h.start();
            h.awaitState("app", "running", T);
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            Map<String, Object> st = awaitResult(h, "ok");
            Path backup = Path.of(((Map<?, ?>) st.get("lastResult")).get("backup").toString());
            assertEquals("v1 data", Files.readString(backup.resolve("items/0/app-data/app.db")));
            assertFalse(Files.exists(home.resolve(".launcher/backups/0.9.0-20200101000000")), "backup.keep=1 drops the older one");
        }
    }

    @Test
    void failingPreUpdateHookChangesNothing() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            folderApp(h, port, "hook.pre-update", "cmd:exit 3");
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

    // ── 정지 확인 (DESIGN §7.3) ──

    @Test
    void updateWaitsWhileTheAppIsBusyAndContinuesWhenItIsReady() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy");
            Files.writeString(busy, "indexing 3 files");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'), "stop-check.url", url(port, "/stop-check"),
                    "stop-check.interval", "200ms");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());

            Map<String, Object> job = awaitJob(h, "waiting-stop");
            assertEquals("indexing 3 files", job.get("waitReason"));
            assertTrue(job.get("waitDeadline") != null);
            Thread.sleep(600);
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue(), "not stopped while busy");
            assertEquals(409, h.post("/apps/app/stop").status(), "other requests wait for the update");

            Files.delete(busy);
            h.await("app", m -> "running".equals(m.get("state")) && "1.1.0".equals(m.get("version")), T, "to run 1.1.0");
            assertEquals("ok", ((Map<?, ?>) awaitResult(h, "ok").get("lastResult")).get("status"));
        }
    }

    @Test
    void stopCheckTimeoutRejectsWithoutEverStoppingTheApp() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy");
            Files.writeString(busy, "long batch");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'), "stop-check.url", url(port, "/stop-check"),
                    "stop-check.interval", "200ms", "stop-check.timeout", "1s");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0").status());
            Map<String, Object> st = awaitResult(h, "rejected");
            String reason = ((Map<?, ?>) st.get("lastResult")).get("reason").toString();
            assertTrue(reason.startsWith("busy-timeout") && reason.contains("long batch"), reason);
            Map<String, Object> m = h.app("app");
            assertEquals(pid, ((Number) m.get("pid")).longValue(), "never stopped");
            assertEquals("1.0.0", m.get("version"));
        }
    }

    @Test
    void stopWaitsForTheAppThenStopsWhenItIsReady() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-stop");
            Files.writeString(busy, "finishing transaction");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();

            assertEquals(202, h.post("/apps/app/stop").status());
            h.await("app", m -> {
                Object op = m.get("lifecycleOperation");
                return op instanceof Map<?, ?> o && "waiting-stop".equals(o.get("stage"));
            }, T, "to wait for stop-check");
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());

            Files.delete(busy);
            h.awaitState("app", "stopped", T);
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void restartStopCheckTimeoutKeepsTheAppRunningAndForceSkipsIt() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-restart");
            Files.writeString(busy, "long background job");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms",
                    "stop-check.timeout", "700ms");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();

            assertEquals(202, h.post("/apps/app/restart").status());
            Map<String, Object> timedOut = h.await("app",
                    m -> m.get("lastLifecycleResult") instanceof Map<?, ?> r && String.valueOf(r.get("status")).startsWith("busy-timeout"),
                    T, "restart to time out");
            assertEquals(pid, ((Number) timedOut.get("pid")).longValue());

            assertEquals(202, h.post("/apps/app/restart?force=true").status());
            h.await("app", m -> "running".equals(m.get("state"))
                    && ((Number) m.get("pid")).longValue() != pid, T, "forced restart to get a new process");
        }
    }

    @Test
    void waitingLifecycleRequestCanBeCancelled() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-cancel-lifecycle");
            Files.writeString(busy, "busy");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms",
                    "stop-check.timeout", "0");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();

            assertEquals(202, h.post("/apps/app/stop").status());
            h.await("app", m -> m.get("lifecycleOperation") instanceof Map<?, ?> o
                    && "waiting-stop".equals(o.get("stage")), T, "stop to wait");
            assertEquals(202, h.post("/apps/app/lifecycle/cancel").status());
            h.await("app", m -> m.get("lastLifecycleResult") instanceof Map<?, ?> r
                    && String.valueOf(r.get("status")).startsWith("cancelled"), T, "stop to be cancelled");
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());
        }
    }

    @Test
    void appTokenCannotCancelAnAdminLifecycleRequest() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-admin-lifecycle");
            Files.writeString(busy, "busy");
            Path home = folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms",
                    "stop-check.timeout", "0", "app-api.allow-restart", "true");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            String appToken = Files.readString(home.resolve(".launcher/app.token")).strip();

            assertEquals(202, h.post("/apps/app/stop").status());
            h.await("app", m -> m.get("lifecycleOperation") instanceof Map<?, ?> o
                    && "waiting-stop".equals(o.get("stage")), T, "admin stop to wait");
            assertEquals(403, h.call("POST", "/apps/app/lifecycle/cancel", appToken).status());
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());
            assertEquals(202, h.post("/apps/app/lifecycle/cancel").status());
        }
    }

    @Test
    void forcedStopAllCancelsAnExistingLifecycleWait() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-force-stop-all");
            Files.writeString(busy, "long job");
            folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms",
                    "stop-check.timeout", "0");
            h.start();
            h.awaitState("app", "running", T);

            assertEquals(202, h.post("/apps/app/restart").status());
            h.await("app", m -> m.get("lifecycleOperation") instanceof Map<?, ?> o
                    && "waiting-stop".equals(o.get("stage")), T, "restart to wait");
            assertEquals(202, h.post("/apps/stop-all?force=true").status());
            h.awaitState("app", "stopped", T);
        }
    }

    @Test
    void appTokenCanCancelItsOwnRestartWait() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy-own-restart");
            Files.writeString(busy, "busy");
            Path home = folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'),
                    "stop-check.url", url(port, "/stop-check"), "stop-check.interval", "200ms",
                    "stop-check.timeout", "0", "app-api.allow-restart", "true");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            String appToken = Files.readString(home.resolve(".launcher/app.token")).strip();

            assertEquals(202, h.call("POST", "/apps/app/restart", appToken).status());
            h.await("app", m -> m.get("lifecycleOperation") instanceof Map<?, ?> o
                    && "waiting-stop".equals(o.get("stage"))
                    && "app".equals(o.get("requestedBy")), T, "app restart to wait");
            assertEquals(202, h.call("POST", "/apps/app/lifecycle/cancel", appToken).status());
            h.await("app", m -> m.get("lastLifecycleResult") instanceof Map<?, ?> r
                    && String.valueOf(r.get("status")).startsWith("cancelled"), T, "app restart to be cancelled");
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());
        }
    }

    @Test
    void waitingUpdateCanBeCancelledAndOnlyTheAdminCanForce() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path busy = tmp.resolve("busy");
            Files.writeString(busy, "busy");
            Path home = folderApp(h, port, "env.STUB_BUSY_FILE", busy.toString().replace('\\', '/'), "stop-check.url",
                    url(port, "/stop-check"), "stop-check.interval", "200ms", "stop-check.timeout", "0",
                    "app-api.allow-apply", "true", "app-api.allow-restart", "true");
            h.start();
            long pid = ((Number) h.awaitState("app", "running", T).get("pid")).longValue();
            String appToken = Files.readString(home.resolve(".launcher/app.token")).strip();
            StubJars.writeWithChecksum(tmp.resolve("drop/app-1.1.0.jar"), "1.1.0", false);
            assertEquals(200, h.post("/apps/app/update/check").status());
            assertEquals(409, h.post("/apps/app/update/cancel").status(), "nothing to cancel yet");

            assertEquals(202, h.call("POST", "/apps/app/update/apply?version=1.1.0", appToken).status());
            Map<String, Object> job = awaitJob(h, "waiting-stop");
            assertEquals(null, job.get("waitDeadline"), "stop-check.timeout=0 is unlimited");
            assertEquals(202, h.call("POST", "/apps/app/update/cancel", appToken).status());
            Map<String, Object> st = awaitResult(h, "rejected");
            assertTrue(((Map<?, ?>) st.get("lastResult")).get("reason").toString().startsWith("cancelled"), st.toString());
            assertEquals(pid, ((Number) h.app("app").get("pid")).longValue());

            assertEquals(400, h.call("POST", "/apps/app/update/apply?version=1.1.0&force=true", appToken).status());
            assertEquals(400, h.call("POST", "/apps/app/restart?force=true", appToken).status());
            assertEquals(202, h.post("/apps/app/update/apply?version=1.1.0&force=true").status());
            h.await("app", m -> "running".equals(m.get("state")) && "1.1.0".equals(m.get("version")), T, "to run 1.1.0 despite busy");
        }
    }

    private static Map<String, Object> awaitJob(LauncherHarness h, String stage) throws Exception {
        long deadline = System.currentTimeMillis() + T.toMillis();
        Map<String, Object> st = null;
        while (System.currentTimeMillis() < deadline) {
            st = h.get("/apps/app/update").body();
            if (st.get("job") instanceof Map<?, ?> j && stage.equals(j.get("stage"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) j;
                return m;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no job at stage " + stage + "; last=" + st + "\n" + h.consoleText());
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

    // ── 끊긴 업데이트의 복구 (DESIGN §7.9) ──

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
    void appStoppedByAnInterruptedUpdateRunsAgainWithoutAutoStart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port, "start.on-launcher-start", "false");
            StubJars.write(home.resolve("versions/1.0.0/app-1.0.0.jar"), "1.0.0");
            Files.writeString(home.resolve("current.txt"), "1.0.0\n");
            Files.createDirectories(home.resolve(".launcher"));
            // 업데이트가 앱을 멈춘 직후 런처가 죽었다 — 포인터는 아직 1.0.0
            Files.writeString(home.resolve(".launcher/update-job.properties"),
                    "id=1.1.0-20261209090000\nversion=1.1.0\nprevious=1.0.0\nstage=stopped\nwasRunning=true\n");
            h.start();
            h.await("app", m -> "running".equals(m.get("state")) && "1.0.0".equals(m.get("version")), T,
                    "the previous version to run again");
            assertFalse(Files.exists(home.resolve(".launcher/update-job.properties")));
        }
    }

    @Test
    void appThatWasNotRunningStaysStoppedAfterAnInterruptedUpdate() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port, "start.on-launcher-start", "false");
            StubJars.write(home.resolve("versions/1.0.0/app-1.0.0.jar"), "1.0.0");
            Files.writeString(home.resolve("current.txt"), "1.0.0\n");
            Files.createDirectories(home.resolve(".launcher"));
            Files.writeString(home.resolve(".launcher/update-job.properties"),
                    "id=1.1.0-20261209090000\nversion=1.1.0\nprevious=1.0.0\nstage=installed\nwasRunning=false\n");
            h.start();
            awaitResult(h, "interrupted");
            Thread.sleep(500);
            assertEquals("stopped", h.state("app"));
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

    @Test
    void rollbackInterruptedByTheLauncherIsFinishedOnTheNextStart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path data = tmp.resolve("app-data");
            Files.createDirectories(data);
            Files.writeString(data.resolve("app.db"), "before update");
            Path home = folderApp(h, port, "backup.paths", data.toString().replace('\\', '/'));
            Path backup = com.applauncher.update.DataBackup.create(List.of(data), home.resolve(".launcher/backups"), "1.1.0-20261209090000");
            Files.writeString(data.resolve("app.db"), "half migrated by 1.1.0");
            StubJars.write(home.resolve("versions/1.0.0/app-1.0.0.jar"), "1.0.0");
            StubJars.write(home.resolve("versions/1.1.0/app-1.1.0.jar"), "1.1.0");
            Files.writeString(home.resolve("current.txt"), "1.1.0\n");
            Files.writeString(home.resolve(".launcher/update-job.properties"), "id=1.1.0-20261209090000\nversion=1.1.0\nprevious=1.0.0\n"
                    + "stage=rolling-back\nwasRunning=true\nrollbackReason=unhealthy-timeout\nbackup=" + backup.toString().replace('\\', '/') + "\n");
            h.start();
            Map<String, Object> st = awaitResult(h, "rolled-back");
            assertEquals("ok", ((Map<?, ?>) st.get("lastResult")).get("restore"));
            assertEquals("before update", Files.readString(data.resolve("app.db")));
            h.await("app", m -> "running".equals(m.get("state")) && "1.0.0".equals(m.get("version")), T, "to run 1.0.0");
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

            // 다음 기동에 새 토큰을 받는다 — 그 재시작의 정상 종료는 앱이 아직 쥔 옛 토큰으로 한다(403 이면 강제 종료로 넘어간다)
            String rotated = Files.readString(home.resolve(".launcher/app.token")).strip();
            assertNotEquals(token, rotated);
            long pid = ((Number) h.app("app").get("pid")).longValue();
            assertEquals(202, h.post("/apps/app/restart").status());
            h.await("app", m -> "running".equals(m.get("state")) && m.get("pid") != null && ((Number) m.get("pid")).longValue() != pid,
                    T, "to run again with a new pid");
            String env2 = new String(java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url(port, "/env"))).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8);
            assertTrue(env2.contains("LAUNCHER_APP_TOKEN=" + rotated), env2);
            assertEquals(200, h.call("GET", "/apps/app/update", rotated).status());
            assertFalse(h.consoleText().contains("shutdown.url answered 403"), h.consoleText());
        }
    }

    @Test
    void appCanRequestItsOwnRestartWhenAllowed() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            // 업데이트를 쓰지 않는 앱 — 설정 변경 적용용 재시작만 허용
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "health.interval", "100ms", "shutdown.url", url(port, "/shutdown"), "app-api.allow-restart", "true");
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            Path other = h.app("other", "health.ready-delay", "100ms");
            StubJars.write(other.resolve("other-1.0.0.jar"), "1.0.0");
            h.start();
            long pid = ((Number) h.awaitState("svc", "running", T).get("pid")).longValue();
            h.awaitState("other", "running", T);
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();

            // 앱은 토큰과 런처 주소를 받는다
            String env = new String(java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url(port, "/env"))).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8);
            assertTrue(env.contains("LAUNCHER_APP_TOKEN=" + token), env);
            assertTrue(env.contains("LAUNCHER_API_URL=http://127.0.0.1:"), env);
            assertEquals(true, h.call("GET", "/apps/svc/update", token).body().get("canRestart"));

            assertEquals(403, h.call("POST", "/apps/svc/stop", token).status());
            assertEquals(401, h.call("POST", "/apps/other/restart", token).status());

            long asked = System.nanoTime();
            assertEquals(202, h.call("POST", "/apps/svc/restart", token).status());
            assertEquals(429, h.call("POST", "/apps/svc/restart", token).status(), "second request within the gap");
            Thread.sleep(2000);
            assertEquals(pid, ((Number) h.app("svc").get("pid")).longValue(), "the app is not stopped right away");
            Map<String, Object> m = h.await("svc", a -> "running".equals(a.get("state")) && a.get("pid") instanceof Number p
                    && p.longValue() != pid, T, "to run again as a new process");
            assertTrue(Duration.ofNanos(System.nanoTime() - asked).compareTo(Duration.ofSeconds(5)) >= 0, "restarted after the delay: " + m);
            assertEquals("running", h.state("other"), "the other app and the launcher are untouched");
        }
    }

    @Test
    void anAdminStopWinsOverAPendingRestartRequestedByTheApp() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "health.interval", "100ms", "shutdown.url", url(port, "/shutdown"), "app-api.allow-restart", "true");
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("svc", "running", T);
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();
            assertEquals(202, h.call("POST", "/apps/svc/restart", token).status());
            assertEquals(202, h.post("/apps/svc/stop").status());     // 앱의 재시작이 실행되기 전(5초 안)에 관리자가 멈춘다
            h.awaitState("svc", "stopped", T);
            Thread.sleep(6500);                                        // 앱이 요청한 재시작이 실행될 시각을 넘긴다
            assertEquals("stopped", h.state("svc"), "the app the admin stopped stays stopped");
            assertTrue(h.consoleText().contains("restart requested by the app skipped"), h.consoleText());
        }
    }

    @Test
    void appRestartIsRefusedWhenNotAllowed() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = folderApp(h, port);                          // 업데이트 앱, allow-restart 기본 false
            h.start();
            h.awaitState("app", "running", T);
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();
            assertEquals(false, h.call("GET", "/apps/app/update", token).body().get("canRestart"));
            Res r = h.call("POST", "/apps/app/restart", token);
            assertEquals(403, r.status());
            assertEquals("forbidden", r.str("code"));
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

    @Test
    void launcherThatCannotLockAnAppLeavesItsTokenFileAlone() throws Exception {
        try (LauncherHarness a = new LauncherHarness(tmp.resolve("a")); LauncherHarness b = new LauncherHarness(tmp.resolve("b"))) {
            Path shared = a.app("shared", "start.on-launcher-start", "false");
            a.start();
            Path token = shared.resolve(".launcher/app.token");
            assertTrue(Files.isRegularFile(token), "the launcher that holds the lock made the token");
            Files.delete(token);   // a 는 토큰을 메모리에 들고 있다 — b 가 새 파일을 만들면 a 의 앱과 어긋난다

            b.app("shared", "home", shared.toString(), "start.on-launcher-start", "false");
            b.start();
            Map<String, Object> m = b.app("shared");
            assertTrue(String.valueOf(m.get("reason")).contains("locked-by-other-launcher"), m.toString());
            assertFalse(Files.exists(token), "a launcher without the lock must not create the app token");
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

    @Test
    void applyWithAWrongVersionDoesNotHammerTheSource() throws Exception {
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer gh = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        int ghPort = gh.getAddress().getPort();
        gh.createContext("/repos/me/app/releases/latest", ex -> {
            lookups.incrementAndGet();
            String dl = "http://127.0.0.1:" + ex.getLocalAddress().getPort() + "/me/app/releases/download/v1.2.0/";
            byte[] b = Json.write(Map.of("tag_name", "v1.2.0", "draft", false, "prerelease", false, "body", "",
                    "assets", List.of(
                            Map.of("name", "app-1.2.0.jar", "state", "uploaded", "size", 10, "browser_download_url", dl + "app-1.2.0.jar"),
                            Map.of("name", "app-1.2.0.jar.sha256", "state", "uploaded", "size", 64,
                                    "browser_download_url", dl + "app-1.2.0.jar.sha256")))).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gh.start();
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = h.app("app", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "update.source", "github", "update.github.repo", "me/app",
                    "update.github.api-base", "http://127.0.0.1:" + ghPort, "update.check", "manual",
                    "start.on-launcher-start", "false");
            StubJars.write(home.resolve("app-1.0.0.jar"), "1.0.0");
            h.start();
            assertEquals(400, h.post("/apps/app/update/apply?version=9.9.9").status());
            int afterFirst = lookups.get();
            assertEquals(1, afterFirst, "the first unknown version is looked up");
            for (int i = 0; i < 5; i++) {
                Res r = h.post("/apps/app/update/apply?version=9.9." + i);
                assertEquals(400, r.status(), r.toString());
                assertEquals("version-mismatch", r.str("code"));
            }
            assertEquals(afterFirst, lookups.get(), "repeated wrong versions within 10s reuse the last lookup");
        } finally {
            gh.stop(0);
        }
    }
}
