package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.applauncher.testkit.LauncherHarness;
import com.applauncher.testkit.StubJars;
import com.applauncher.util.Networks;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 자동 등록 앱의 감시 — {@code on-down=pause}(OFFLINE), 승인 전 앱, 다른 PC 의 원격 앱(DESIGN §9.6). 설정 파일을 직접 써서 본다. */
@Tag("scenario")
class PauseAndRemoteScenarioTest {

    private static final Duration T = Duration.ofSeconds(30);
    /** 시험에서 "같은 서브넷의 다른 PC" 로 볼 주소 — 루프백 대역이라 이 PC 에서 열 수 있다. */
    static final String REMOTE = "127.0.0.2";

    @TempDir
    Path tmp;

    @AfterEach
    void resetNet() {
        Networks.useForTests(null);
    }

    static void pretendRemoteIsAnotherPc() {
        Networks.useForTests(a -> a.getHostAddress().equals(REMOTE) ? Networks.Where.SAME_SUBNET
                : a.isLoopbackAddress() ? Networks.Where.THIS_MACHINE : Networks.Where.OTHER);
    }

    private static String url(int port, String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static long pid(Map<String, Object> m) {
        return ((Number) m.get("pid")).longValue();
    }

    @Test
    void anUnapprovedAppIsWatchedButNeverStarted() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("reg", "origin", "registered", "approved", "false", "jar.path", "reg-1.0.0.jar",
                    "start.on-launcher-start", "true");
            StubJars.write(home.resolve("reg-1.0.0.jar"), "1.0.0");
            h.start();
            Map<String, Object> m = h.awaitState("reg", "offline", T);
            assertEquals(false, m.get("approved"));
            assertEquals("registered", m.get("origin"));
            assertEquals(409, h.post("/apps/reg/start").status());
            assertEquals("not-approved", h.post("/apps/reg/start").str("code"));
            assertEquals("not-approved", h.post("/apps/reg/restart").str("code"));
            assertEquals(202, h.post("/apps/reg/stop").status(), "stop is allowed before approval");
            h.awaitState("reg", "stopped", T);
            assertTrue(Files.notExists(home.resolve("logs")) || Files.list(home.resolve("logs")).findAny().isEmpty(), "never launched");
        }
    }

    @Test
    void aPausedAppIsNotRestartedWhenItDiesAndStartsAgainOnRequest() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = h.app("reg", "origin", "registered", "jar.path", "reg-1.0.0.jar", "env.STUB_PORT", String.valueOf(port),
                    "health.url", url(port, "/health"), "health.interval", "100ms", "shutdown.url", url(port, "/shutdown"));
            StubJars.write(home.resolve("reg-1.0.0.jar"), "1.0.0");
            h.start();
            h.awaitState("reg", "offline", T);                  // 런처 밖에서 뜨는 앱 — 기동 때 띄우지 않는다
            assertEquals(202, h.post("/apps/reg/start").status());
            long first = pid(h.awaitState("reg", "running", T));
            ProcessHandle.of(first).ifPresent(ProcessHandle::destroyForcibly);
            Map<String, Object> m = h.awaitState("reg", "offline", T);
            assertTrue(String.valueOf(m.get("reason")).contains("monitoring paused"), String.valueOf(m.get("reason")));
            Thread.sleep(500);
            assertEquals("offline", h.state("reg"), "on-down=pause does not restart");
            assertEquals(202, h.post("/apps/reg/start").status());
            long second = pid(h.awaitState("reg", "running", T));
            assertTrue(second != first);
        }
    }

    @Test
    void aPausedAppThatStopsAnsweringIsLeftRunningAndCanBeWatchedAgain() throws Exception {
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
            Files.writeString(sick, "x");
            h.awaitState("reg", "offline", T);
            assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the unresponsive process is not killed");
            Files.delete(sick);
            assertEquals(202, h.post("/apps/reg/start").status());
            assertEquals(pid, pid(h.awaitState("reg", "running", T)), "start watches the same process again");
            assertEquals(202, h.post("/apps/reg/stop").status());
            h.awaitState("reg", "stopped", T);
        }
    }

    @Test
    void handWrittenAppsStillRestart() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path home = h.app("plain", "jar.path", "plain-1.0.0.jar", "health.ready-delay", "200ms");
            StubJars.write(home.resolve("plain-1.0.0.jar"), "1.0.0");
            h.start();
            long first = pid(h.awaitState("plain", "running", T));
            ProcessHandle.of(first).ifPresent(ProcessHandle::destroyForcibly);
            long second = pid(h.await("plain", m -> "running".equals(m.get("state")) && m.get("pid") != null && pid(m) != first, T,
                    "to run again"));
            assertTrue(second != first);
        }
    }

    /** 원격 앱 흉내 — {@link #REMOTE} 에서 /health(healthy 일 때 200) · /shutdown(토큰을 기록). */
    static final class FakeRemoteApp implements AutoCloseable {
        final HttpServer server;
        final AtomicBoolean healthy = new AtomicBoolean(true);
        final AtomicReference<String> shutdownToken = new AtomicReference<>();
        final AtomicBoolean acceptShutdown = new AtomicBoolean(true);

        FakeRemoteApp() throws IOException {
            server = HttpServer.create(new InetSocketAddress(REMOTE, 0), 8);
            server.createContext("/health", ex -> {
                ex.sendResponseHeaders(healthy.get() ? 200 : 503, -1);
                ex.close();
            });
            server.createContext("/shutdown", ex -> {
                shutdownToken.set(ex.getRequestHeaders().getFirst("X-Launcher-Token"));
                ex.sendResponseHeaders(acceptShutdown.get() ? 202 : 500, -1);
                ex.close();
            });
            server.start();
        }

        String url(String path) {
            return "http://" + REMOTE + ":" + server.getAddress().getPort() + path;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    static FakeRemoteApp fakeRemoteOrSkip() {
        try {
            return new FakeRemoteApp();
        } catch (IOException e) {
            assumeTrue(false, "cannot listen on " + REMOTE + ": " + e);
            return null;
        }
    }

    @Test
    void aRemoteAppIsWatchedAndCanOnlyBeAskedToShutDown() throws Exception {
        pretendRemoteIsAnotherPc();
        try (FakeRemoteApp app = fakeRemoteOrSkip(); LauncherHarness h = new LauncherHarness(tmp)) {
            h.app("far", "origin", "registered", "run.type", "remote", "remote.host", REMOTE, "remote.home", "C:/apps/far",
                    "health.url", app.url("/health"), "health.interval", "100ms", "health.failure-threshold", "2",
                    "shutdown.url", app.url("/shutdown"));
            h.start();
            Map<String, Object> m = h.awaitState("far", "running", T);
            assertEquals(REMOTE, m.get("remoteHost"));
            assertEquals(null, m.get("pid"));
            assertEquals("remote-app", h.post("/apps/far/start").str("code"));
            assertEquals("remote-app", h.post("/apps/far/restart").str("code"));

            app.healthy.set(false);
            h.awaitState("far", "offline", T);
            app.healthy.set(true);
            Thread.sleep(400);
            assertEquals("offline", h.state("far"), "OFFLINE does not poll");
            assertEquals(202, h.post("/apps/far/start").status(), "start on OFFLINE resumes watching");
            h.awaitState("far", "running", T);

            app.acceptShutdown.set(false);
            LauncherHarness.Res r = h.post("/apps/far/stop");
            assertEquals(502, r.status());
            assertEquals("shutdown-failed", r.str("code"));
            assertEquals("running", h.state("far"), "a refused shutdown leaves the state");

            app.acceptShutdown.set(true);
            assertEquals(200, h.post("/apps/far/stop").status());
            assertEquals("stopped", h.state("far"));
            String token = Files.readString(h.home.resolve("apps-home/far/.launcher/app.token")).strip();
            assertEquals(token, app.shutdownToken.get(), "the shutdown request carries the app token");

            assertEquals(202, h.post("/apps/stop-all").status());
            Thread.sleep(300);
            assertFalse(h.state("far").equals("stopping"));
        }
    }
}
