package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.testkit.LauncherHarness;
import com.applauncher.testkit.StubJars;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 앱의 종료 예고 — {@code POST /apps/{id}/lifecycle} (DESIGN §9.8.1). */
@Tag("scenario")
class LifecycleScenarioTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;

    @AfterEach
    void resetNet() {
        com.applauncher.util.Networks.useForTests(null);
    }

    private static String url(int port, String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static long pid(Map<String, Object> m) {
        return ((Number) m.get("pid")).longValue();
    }

    private static String get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url(port, path))).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    private static void quit(int port, int code) throws Exception {
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url(port, "/quit?code=" + code)))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 정상 종료 요청만 쓰는 앱 — 앱용 API 없이 토큰을 받는다. */
    private static Path announcingApp(LauncherHarness h, int port) throws Exception {
        Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "env.STUB_ANNOUNCE_STOP", "1", "health.url", url(port, "/health"),
                "health.interval", "100ms", "shutdown.url", url(port, "/shutdown"));
        StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
        return home;
    }

    @Test
    void anAdoptedAppThatAnnouncesItsShutdownIsStoppedNotRestarted() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            // 앱은 기동 때 받은 런처 주소로 알린다 — 다시 뜬 런처도 같은 포트여야 한다(운영처럼)
            h.launcher("on-shutdown", "leave-running").launcher("api.port", String.valueOf(LauncherHarness.freePort()));
            int port = LauncherHarness.freePort();
            Path home = announcingApp(h, port);
            h.start();
            long pid = pid(h.awaitState("svc", "running", T));

            // 앱용 API 를 쓰지 않아도 알림 주소를 받는다 — LAUNCHER_API_URL 은 그대로 받지 않는다
            String env = get(port, "/env");
            assertTrue(env.contains("LAUNCHER_LIFECYCLE_URL=http://127.0.0.1:"), env);
            assertFalse(env.contains("LAUNCHER_API_URL="), env);

            // 런처를 다시 띄우면 같은 프로세스에 붙는다 — 이제 종료 코드를 알 수 없다
            h.stopLauncher();
            h.start();
            assertEquals(pid, pid(h.awaitState("svc", "running", T)));

            quit(port, 0);
            Map<String, Object> m = h.awaitState("svc", "stopped", T);
            assertTrue(String.valueOf(m.get("reason")).contains("shut itself down"), String.valueOf(m.get("reason")));
            @SuppressWarnings("unchecked")
            Map<String, Object> last = (Map<String, Object>) m.get("lastLifecycle");
            assertEquals("stopping", last.get("event"));
            assertEquals(pid, ((Number) last.get("pid")).longValue());
            assertEquals("stub-quit", last.get("reason"));
            Thread.sleep(500);
            assertEquals("stopped", h.state("svc"), "an announced exit is not a crash");
            assertEquals(0, ((Number) h.app("svc").get("crashesInWindow")).intValue());
            assertTrue(Files.readString(home.resolve(".launcher/state.properties")).contains("desired=stopped"));
        }
    }

    @Test
    void withoutTheNoticeAnAdoptedExitIsStillACrash() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.launcher("on-shutdown", "leave-running");
            int port = LauncherHarness.freePort();
            Path home = h.app("svc", "env.STUB_PORT", String.valueOf(port), "health.url", url(port, "/health"),
                    "health.interval", "100ms", "shutdown.url", url(port, "/shutdown"));
            StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            h.start();
            long pid = pid(h.awaitState("svc", "running", T));
            h.stopLauncher();
            h.start();
            assertEquals(pid, pid(h.awaitState("svc", "running", T)));
            quit(port, 0);
            long next = pid(h.await("svc", m -> "running".equals(m.get("state")) && m.get("pid") != null && pid(m) != pid, T,
                    "to be restarted"));
            assertNotEquals(pid, next);
        }
    }

    @Test
    void aKnownErrorCodeWinsOverTheNotice() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            announcingApp(h, port);
            h.start();
            long pid = pid(h.awaitState("svc", "running", T));
            quit(port, 3);
            long next = pid(h.await("svc", m -> "running".equals(m.get("state")) && m.get("pid") != null && pid(m) != pid, T,
                    "to be restarted"));
            assertNotEquals(pid, next);
            Map<String, Object> m = h.app("svc");
            assertEquals(1, ((Number) m.get("crashesInWindow")).intValue());
            assertTrue(h.consoleText().contains("exited with code 3 after announcing its shutdown"), h.consoleText());
        }
    }

    @Test
    void aChildThatExitsWithCodeZeroAfterTheNoticeIsStopped() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            announcingApp(h, port);
            h.start();
            h.awaitState("svc", "running", T);
            quit(port, 0);
            Map<String, Object> m = h.awaitState("svc", "stopped", T);
            assertTrue(String.valueOf(m.get("reason")).contains("exited normally (code 0) after announcing its shutdown"),
                    String.valueOf(m.get("reason")));
        }
    }

    @Test
    void theNoticeIsCheckedAndOnlyTakesTheAppsOwnToken() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = announcingApp(h, port);
            Path other = h.app("other", "health.ready-delay", "100ms");
            StubJars.write(other.resolve("other-1.0.0.jar"), "1.0.0");
            h.start();
            long pid = pid(h.awaitState("svc", "running", T));
            h.awaitState("other", "running", T);
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();
            String otherToken = Files.readString(other.resolve(".launcher/app.token")).strip();
            String path = "/apps/svc/lifecycle";
            String ok = "{\"event\":\"stopping\",\"pid\":" + pid + "}";

            assertEquals(401, h.sendAs(null, "POST", path, ok).status());
            assertEquals(401, h.sendAs(otherToken, "POST", path, ok).status());
            assertEquals(403, h.sendAs(h.adminToken(), "POST", path, ok).status(), "the admin token is not the app");
            assertEquals(405, h.sendAs(token, "GET", path, "").status());
            assertEquals("bad-event", h.sendAs(token, "POST", path, "{\"event\":\"hello\",\"pid\":" + pid + "}").str("code"));
            assertEquals("bad-request", h.sendAs(token, "POST", path, "{\"event\":\"stopping\"}").str("code"), "pid is required");
            LauncherHarness.Res wrong = h.sendAs(token, "POST", path, "{\"event\":\"stopping\",\"pid\":" + (pid + 100_000) + "}");
            assertEquals(409, wrong.status());
            assertEquals("pid-mismatch", wrong.str("code"));
            // 앱 토큰은 다른 경로에는 여전히 쓸 수 없다(앱용 API 가 꺼진 앱)
            assertEquals(401, h.call("GET", "/apps/svc/update", token).status());

            // 예고했지만 끝나지 않으면 shutdown.timeout(5s) 뒤 평소 감시로 돌아간다
            LauncherHarness.Res r = h.sendAs(token, "POST", path, ok);
            assertEquals(202, r.status());
            assertEquals("accepted", r.str("code"));
            assertTrue(h.state("svc").equals("running") && String.valueOf(h.app("svc").get("reason")).contains("announced its shutdown"));
            assertEquals("already noted", h.sendAs(token, "POST", path, ok).str("message"));
            h.await("svc", m -> !String.valueOf(m.get("reason")).contains("announced"), T, "to drop the notice");
            assertEquals("running", h.state("svc"));
            assertTrue(h.consoleText().contains("watching it as usual"), h.consoleText());

            // 런처가 멈추는 중이거나 멈춘 앱의 예고는 받기만 한다
            assertEquals(202, h.post("/apps/svc/stop").status());
            h.awaitState("svc", "stopped", T);
            LauncherHarness.Res late = h.sendAs(token, "POST", path, ok);
            assertEquals(202, late.status());
            assertEquals("ignored", late.str("code"));
            assertEquals("stopped", h.state("svc"));
        }
    }

    // ── 생존 알림 (DESIGN §9.8.3) ──

    @Test
    void anAliveNoticeResumesWatchingAPausedAppOnceItAnswers() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path sick = tmp.resolve("sick");
            Path home = h.app("reg", "origin", "registered", "jar.path", "reg-1.0.0.jar", "env.STUB_PORT", String.valueOf(port),
                    "env.STUB_UNHEALTHY_FILE", sick.toString().replace('\\', '/'), "health.url", url(port, "/health"),
                    "health.interval", "100ms", "health.failure-threshold", "2", "shutdown.url", url(port, "/shutdown"));
            StubJars.write(home.resolve("reg-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("reg", "offline", T);
            h.post("/apps/reg/start");
            long pid = pid(h.awaitState("reg", "running", T));
            String token = Files.readString(home.resolve(".launcher/app.token")).strip();
            String path = "/apps/reg/lifecycle";
            String alive = "{\"event\":\"alive\",\"pid\":" + pid + "}";

            assertEquals("monitored", h.sendAs(token, "POST", path, alive).str("code"), "a watched app: nothing to do");
            assertEquals("pid-mismatch", h.sendAs(token, "POST", path, "{\"event\":\"alive\",\"pid\":" + (pid + 100_000) + "}").str("code"));
            assertEquals("bad-request", h.sendAs(token, "POST", path, "{\"event\":\"alive\"}").str("code"), "pid is required");

            // 잠깐 답하지 않아 감시를 멈췄다 — 지금은 앱이 다시 일어나도 아무도 알려 주지 않는다(G3)
            Files.writeString(sick, "x");
            h.awaitState("reg", "offline", T);
            LauncherHarness.Res stillSick = h.sendAs(token, "POST", path, alive);
            assertEquals(202, stillSick.status());
            assertEquals("checking", stillSick.str("code"));
            Thread.sleep(500);
            assertEquals("offline", h.state("reg"), "it still does not answer - stays offline");

            Files.delete(sick);
            assertEquals("checking", h.sendAs(token, "POST", path, alive).str("code"));
            Map<String, Object> m = h.awaitState("reg", "running", T);
            assertEquals(pid, pid(m), "the same process is watched again");
            assertTrue(m.get("lastAliveAt") != null);
            assertTrue(h.consoleText().contains("alive again"), h.consoleText());

            // 사람이 멈춘 앱은 그대로 둔다 — 그 프로세스는 이미 없다
            assertEquals(202, h.post("/apps/reg/stop").status());
            h.awaitState("reg", "stopped", T);
            assertEquals(409, h.sendAs(token, "POST", path, alive).status());
            assertEquals("stopped", h.state("reg"));
        }
    }

    @Test
    void anAliveNoticeResumesWatchingARemoteApp() throws Exception {
        PauseAndRemoteScenarioTest.pretendRemoteIsAnotherPc();
        try (PauseAndRemoteScenarioTest.FakeRemoteApp app = PauseAndRemoteScenarioTest.fakeRemoteOrSkip();
             LauncherHarness h = new LauncherHarness(tmp)) {
            h.app("far", "origin", "registered", "run.type", "remote", "remote.host", PauseAndRemoteScenarioTest.REMOTE,
                    "remote.home", "C:/apps/far", "health.url", app.url("/health"), "health.interval", "100ms",
                    "health.failure-threshold", "2", "shutdown.url", app.url("/shutdown"));
            h.start();
            h.awaitState("far", "running", T);
            String token = Files.readString(h.home.resolve("apps-home/far/.launcher/app.token")).strip();
            String path = "/apps/far/lifecycle";

            app.healthy.set(false);
            h.awaitState("far", "offline", T);
            assertEquals("checking", h.sendAs(token, "POST", path, "{\"event\":\"alive\"}").str("code"));
            Thread.sleep(400);
            assertEquals("offline", h.state("far"));
            app.healthy.set(true);
            assertEquals("checking", h.sendAs(token, "POST", path, "{\"event\":\"alive\"}").str("code"));
            h.awaitState("far", "running", T);

            assertEquals(200, h.post("/apps/far/stop").status());
            LauncherHarness.Res r = h.sendAs(token, "POST", path, "{\"event\":\"alive\"}");
            assertEquals(200, r.status());
            assertEquals("not-monitored", r.str("code"), "a stopped app stays stopped");
            assertEquals("stopped", h.state("far"));
        }
    }

    @Test
    void aRemoteAppThatAnnouncesItsShutdownIsStoppedWithinSeconds() throws Exception {
        PauseAndRemoteScenarioTest.pretendRemoteIsAnotherPc();
        try (PauseAndRemoteScenarioTest.FakeRemoteApp app = PauseAndRemoteScenarioTest.fakeRemoteOrSkip();
             LauncherHarness h = new LauncherHarness(tmp)) {
            // 평소 감시는 10분 간격 · 3회 — 예고가 없으면 약 30분 뒤에야 안다
            h.app("far", "origin", "registered", "run.type", "remote", "remote.host", PauseAndRemoteScenarioTest.REMOTE,
                    "remote.home", "C:/apps/far", "health.url", app.url("/health"), "health.interval", "10m",
                    "health.failure-threshold", "3", "shutdown.url", app.url("/shutdown"), "shutdown.timeout", "2s");
            h.start();
            h.awaitState("far", "running", T);
            String token = Files.readString(h.home.resolve("apps-home/far/.launcher/app.token")).strip();
            String path = "/apps/far/lifecycle";

            // 예고 뒤에도 계속 답하면 shutdown.timeout 뒤 예고를 버린다
            assertEquals("accepted", h.sendAs(token, "POST", path, "{\"event\":\"stopping\"}").str("code"));
            Thread.sleep(800);
            assertEquals("running", h.state("far"));
            h.await("far", m -> !String.valueOf(m.get("reason")).contains("announced"), T, "to drop the notice");

            assertEquals("accepted", h.sendAs(token, "POST", path, "{\"event\":\"stopping\",\"reason\":\"context-closed\"}").str("code"));
            app.healthy.set(false);
            Map<String, Object> m = h.awaitState("far", "stopped", Duration.ofSeconds(5));
            assertTrue(String.valueOf(m.get("reason")).contains("shut itself down"), String.valueOf(m.get("reason")));
            @SuppressWarnings("unchecked")
            Map<String, Object> last = (Map<String, Object>) m.get("lastLifecycle");
            assertNull(last.get("pid"));
            assertEquals("context-closed", last.get("reason"));
            assertNull(app.shutdownToken.get(), "the launcher sent nothing to the app");
        }
    }
}
