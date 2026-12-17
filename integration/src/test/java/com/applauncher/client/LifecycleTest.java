package com.applauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** 종료 예고(DESIGN §9.8.1) — 보내지 않는 경우, 본문과 토큰, 한 번만, 느린 런처에도 2초 남짓에서 돌아오기. */
class LifecycleTest {

    private static final String TOKEN = "d".repeat(64);

    @Test
    void whenNotToAnnounce() {
        LauncherLifecycle off = new LauncherLifecycle(false, "http://127.0.0.1:7070", TOKEN, "demo");
        off.markReady();
        assertEquals("turned off", off.announceStopping("x").detail());

        LauncherLifecycle l = new LauncherLifecycle(true, "http://127.0.0.1:7070", TOKEN, "demo");
        assertTrue(l.announceStopping("x").detail().contains("never became ready"), "a failed start is a crash, not a clean stop");
        l.markReady();
        l.launcherRequestedShutdown();
        assertTrue(l.announceStopping("x").detail().contains("launcher asked"));

        LauncherLifecycle none = new LauncherLifecycle(true, "", "", "demo");
        none.markReady();
        assertTrue(none.announceStopping("x").detail().contains("not managed"));

        LauncherLifecycle far = new LauncherLifecycle(true, "http://8.8.8.8:7070", TOKEN, "demo");
        far.markReady();
        assertTrue(far.announceStopping("x").detail().contains("not this PC"), "the token is not sent outside this PC and its subnet");
        assertFalse(far.toString().contains(TOKEN));
    }

    @Test
    void settingsComeFromTheLauncherEnvironment() {
        LauncherSettings fromLauncher = new LauncherSettings(true, "", TOKEN, "demo", null);
        LauncherLifecycle l = LauncherLifecycle.of(fromLauncher, null, Map.of("LAUNCHER_LIFECYCLE_URL", "http://127.0.0.1:7070"));
        l.markReady();
        assertNull(l.skipReason(), "LAUNCHER_LIFECYCLE_URL is used when there is no LAUNCHER_API_URL");
        LauncherLifecycle off = LauncherLifecycle.of(fromLauncher, null,
                Map.of("LAUNCHER_LIFECYCLE_URL", "http://127.0.0.1:7070", "APP_LAUNCHER_LIFECYCLE", "false"));
        off.markReady();
        assertEquals("turned off", off.skipReason());
        LauncherLifecycle on = LauncherLifecycle.of(fromLauncher, true,
                Map.of("LAUNCHER_LIFECYCLE_URL", "http://127.0.0.1:7070", "APP_LAUNCHER_LIFECYCLE", "false"));
        on.markReady();
        assertNull(on.skipReason(), "the app setting wins over the environment");
    }

    @Test
    void announcesOnceWithItsPidAndToken() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            LauncherLifecycle l = new LauncherLifecycle(true, "", "", "demo");
            l.useRegistration(launcher.url(), TOKEN, "demo");
            l.markReady();
            LauncherLifecycle.Outcome o = l.announceStopping("context-closed");
            assertTrue(o.sent());
            assertEquals(202, o.status());
            assertEquals("accepted", o.detail());
            assertEquals(1, launcher.requests().size());
            String req = launcher.requests().get(0);
            assertTrue(req.startsWith("Bearer " + TOKEN + " | "), req);
            assertTrue(req.contains("\"event\":\"stopping\"") && req.contains("\"pid\":" + ProcessHandle.current().pid())
                    && req.contains("\"reason\":\"context-closed\""), req);
            assertEquals("already announced", l.announceStopping("again").detail());
            assertEquals(1, launcher.requests().size());
        }
    }

    @Test
    void aSlowLauncherDoesNotHoldTheShutdown() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            launcher.delayMillis.set(5000);
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo");
            l.markReady();
            long t0 = System.nanoTime();
            LauncherLifecycle.Outcome o = l.announceStopping("context-closed");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertFalse(o.sent() && o.status() / 100 == 2, String.valueOf(o));
            assertTrue(ms < 3_000, "returned after " + ms + "ms");
        }
    }

    @Test
    void anOlderLauncherAnswersNotFound() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            launcher.status.set(404);
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo");
            l.markReady();
            assertEquals(404, l.announceStopping("x").status());
        }
    }

    @Test
    void noLauncherListeningIsQuietlyIgnored() throws Exception {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        LauncherLifecycle l = new LauncherLifecycle(true, "http://127.0.0.1:" + port, TOKEN, "demo");
        l.markReady();
        LauncherLifecycle.Outcome o = l.announceStopping("x");
        assertFalse(o.sent());
        assertEquals(0, o.status());
    }
    // ── 생존 알림 (DESIGN §9.8.3) ──

    private static long alives(LifecycleTestLauncher l) {
        return l.requests().stream().filter(r -> r.contains("\"event\":\"alive\"")).count();
    }

    private static void waitFor(java.util.function.BooleanSupplier cond, String what) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        while (!cond.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    @Test
    void aliveNoticesGoOutPeriodicallyUntilTheAppStops() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo").aliveInterval(java.time.Duration.ofMillis(50));
            l.markReady();
            waitFor(() -> alives(launcher) >= 3, "three alive notices");
            String req = launcher.requests().get(0);
            assertTrue(req.startsWith("Bearer " + TOKEN + " | ") && req.contains("\"pid\":" + ProcessHandle.current().pid()), req);
            assertTrue(l.announceStopping("context-closed").sent());
            long after = alives(launcher);
            Thread.sleep(300);
            assertTrue(alives(launcher) <= after + 1, "no alive notices after the stop notice");
            assertNull(l.aliveProblem());
        }
    }

    @Test
    void anOlderLauncherEndsAliveNotices() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            launcher.status.set(400);                          // 0.2.0 의 첫 구현: alive 를 모른다(bad-event)
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo").aliveInterval(java.time.Duration.ofMillis(30));
            l.markReady();
            waitFor(() -> l.aliveProblem() != null, "alive notices to stop");
            assertTrue(l.aliveProblem().contains("older launcher"), l.aliveProblem());
            Thread.sleep(200);
            assertEquals(1, alives(launcher));
        }
    }

    @Test
    void aRejectedTokenFromARegistrationRegistersAgain() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            launcher.status.set(401);
            java.util.concurrent.atomic.AtomicInteger again = new java.util.concurrent.atomic.AtomicInteger();
            LauncherLifecycle l = new LauncherLifecycle(true, "", "", "demo").aliveInterval(java.time.Duration.ofMillis(30))
                    .onTokenRejected(again::incrementAndGet);
            l.markReady();
            Thread.sleep(150);
            assertEquals(0, alives(launcher), "no token yet - nothing is sent");
            l.useRegistration(launcher.url(), TOKEN, "demo");
            waitFor(() -> again.get() == 1, "a new registration to be asked for");
            Thread.sleep(200);
            assertEquals(1, alives(launcher), "waits for the new token");
            assertEquals(1, again.get());

            launcher.status.set(202);
            l.useRegistration(launcher.url(), "f".repeat(64), "demo");  // 다시 등록했다
            waitFor(() -> alives(launcher) >= 3, "alive notices with the new token");
            assertTrue(launcher.requests().get(launcher.requests().size() - 1).startsWith("Bearer " + "f".repeat(64)));
        }
    }

    @Test
    void aRejectedTokenFromTheLauncherEndsAliveNotices() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            launcher.status.set(401);
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo").aliveInterval(java.time.Duration.ofMillis(30))
                    .onTokenRejected(() -> { throw new AssertionError("a launcher-started app does not register"); });
            l.markReady();
            waitFor(() -> l.aliveProblem() != null, "alive notices to stop");
            assertTrue(l.aliveProblem().contains("rotated"), l.aliveProblem());
        }
    }

    @Test
    void aliveNoticesCanBeTurnedOff() throws Exception {
        try (LifecycleTestLauncher launcher = new LifecycleTestLauncher()) {
            LauncherLifecycle l = new LauncherLifecycle(true, launcher.url(), TOKEN, "demo").aliveInterval(java.time.Duration.ZERO);
            l.markReady();
            Thread.sleep(200);
            assertEquals(0, alives(launcher));
        }
    }
}
