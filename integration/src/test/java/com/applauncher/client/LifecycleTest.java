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
}
