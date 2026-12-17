package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.PauseAndRemoteScenarioTest.FakeRemoteApp;
import com.applauncher.testkit.LauncherHarness;
import com.applauncher.testkit.LauncherHarness.Res;
import com.applauncher.testkit.StubJars;
import com.applauncher.util.Json;
import com.applauncher.util.Networks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code POST /register} — 앱이 스스로 등록하고, 다시 알리고, 승인받는다(DESIGN §9.6). 앱은 시험이 런처 밖에서 띄운다. */
@Tag("scenario")
class RegisterScenarioTest {

    private static final Duration T = Duration.ofSeconds(30);
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();

    @TempDir
    Path tmp;
    private final List<Process> started = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        started.forEach(Process::destroyForcibly);
        Networks.useForTests(null);
    }

    /** 사람이 띄운 것처럼 — 런처 환경변수 없이 {@code java -jar} 로. */
    private Process runByHand(Path home, Path jar, int port) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(JAVA, "-Xmx64m", "-jar", jar.toString(), "--from-test").directory(home.toFile());
        pb.environment().keySet().removeIf(k -> k.startsWith("LAUNCHER_"));
        pb.environment().put("STUB_PORT", String.valueOf(port));
        pb.redirectErrorStream(true).redirectOutput(home.resolve("by-hand.log").toFile());
        Process p = pb.start();
        started.add(p);
        long until = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < until) {
            try (java.net.Socket ignored = new java.net.Socket("127.0.0.1", port)) {
                return p;
            } catch (java.io.IOException e) {
                Thread.sleep(50);
            }
        }
        throw new AssertionError("the hand-started app did not open port " + port);
    }

    private static String body(String id, long pid, Path home, Path jar, int port, String... extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("pid", pid);
        m.put("version", "1.0.0");
        m.put("home", home.toString());
        m.put("jar", jar.toString());
        m.put("javaBin", JAVA);
        m.put("javaOpts", List.of("-Xmx64m", "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n"));
        m.put("args", List.of("--from-test"));
        m.put("env", Map.of("STUB_PORT", String.valueOf(port)));
        m.put("healthUrl", "http://127.0.0.1:" + port + "/health");
        m.put("shutdownUrl", "http://127.0.0.1:" + port + "/shutdown");
        for (int i = 0; i + 1 < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        return Json.write(m);
    }

    @Test
    void anAppRegistersItselfIsWatchedAndStartsOnlyAfterApproval() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.start();
            Path home = Files.createDirectories(tmp.resolve("by-hand/app"));
            Path jar = StubJars.write(home.resolve("hand-1.0.0.jar"), "1.0.0");
            int port = LauncherHarness.freePort();
            Process p = runByHand(home, jar, port);

            Res r = h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), home, jar, port));
            assertEquals(201, r.status(), String.valueOf(r.body()));
            assertEquals("registered", r.str("result"));
            assertEquals(false, r.body().get("approved"));
            String token = r.str("token");
            assertEquals(64, token.length());
            assertNull(r.body().get("apiUrl"), "no app API without updates or allow-restart");

            String file = Files.readString(h.home.resolve("apps/hand.properties"));
            assertTrue(file.contains("origin=registered") && file.contains("approved=false") && file.contains("on-down=pause"), file);
            assertTrue(file.contains("start.on-launcher-start=false"), file);
            assertTrue(file.contains("java.opts=-Xmx64m\n"), "the debugger option is dropped: " + file);
            assertTrue(file.contains("env.STUB_PORT=" + port), file);
            Map<String, Object> m = h.awaitState("hand", "running", T);
            assertEquals(p.pid(), ((Number) m.get("pid")).longValue(), "the hand-started process is adopted");

            assertEquals("already-running", h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), home, jar, port)).str("code"));
            assertEquals("not-approved", h.post("/apps/hand/restart").str("code"));

            // 멈추면 다시 띄우지 않는다 — 다시 알림으로만 붙는다
            assertEquals(202, h.post("/apps/hand/stop").status());
            h.awaitState("hand", "stopped", T);
            assertFalse(p.isAlive());
            Process q = runByHand(home, jar, port);
            Res again = h.rawPost("127.0.0.1", "/register", body("hand", q.pid(), home, jar, port));
            assertEquals(200, again.status(), String.valueOf(again.body()));
            assertEquals("adopted", again.str("result"));
            assertNotEquals(token, again.str("token"), "a new token for each process");
            assertEquals(q.pid(), ((Number) h.awaitState("hand", "running", T).get("pid")).longValue());

            // 승인 — 그 뒤로 런처가 띄울 수 있다
            Res info = h.get("/apps/hand/approve");
            assertEquals(200, info.status());
            assertTrue(String.valueOf(info.body().get("app")).contains("jarSha256"));
            assertEquals(200, h.post("/apps/hand/approve").status());
            String approvedFile = Files.readString(h.home.resolve("apps/hand.properties"));
            assertTrue(approvedFile.contains("\napproved=true\n"), approvedFile);
            assertFalse(approvedFile.contains("not approved yet"), approvedFile);
            assertEquals(202, h.post("/apps/hand/restart").status());
            Map<String, Object> relaunched = h.await("hand", x -> "running".equals(x.get("state")) && x.get("pid") != null
                    && ((Number) x.get("pid")).longValue() != q.pid(), T, "to run under the launcher");
            assertTrue(relaunched.get("logFile") != null);
        }
    }

    @Test
    void aPublicGithubRepoRegistersUpdatesWithTheVersionLayout() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp).launcher("monitor.update-check", "manual")) {   // GitHub 를 부르지 않게
            h.start();
            Path home = Files.createDirectories(tmp.resolve("by-hand/app"));
            Path jar = StubJars.write(home.resolve("hand-1.0.0.jar"), "1.0.0");
            int port = LauncherHarness.freePort();
            Process p = runByHand(home, jar, port);
            String json = body("hand", p.pid(), home, jar, port).replaceFirst("\\}$", ",\"github\":{\"repo\":\"owner/hand\",\"apply\":\"auto\"}}");

            Res r = h.rawPost("127.0.0.1", "/register", json);
            assertEquals(201, r.status(), String.valueOf(r.body()));
            assertTrue(String.valueOf(r.body().get("warnings")).contains("from now on start"), String.valueOf(r.body()));
            assertTrue(r.str("apiUrl").startsWith("http://127.0.0.1:"), "an app with updates gets the app API");
            String file = Files.readString(h.home.resolve("apps/hand.properties"));
            assertTrue(file.contains("update.source=github") && file.contains("update.github.repo=owner/hand"), file);
            assertTrue(file.contains("update.apply=auto") && file.contains("jar.name=hand-{version}.jar"), file);
            assertFalse(file.contains("jar.path="), file);
            assertTrue(Files.isRegularFile(home.resolve("versions/1.0.0/hand-1.0.0.jar")));
            assertEquals("1.0.0", Files.readString(home.resolve("current.txt")).strip());
            h.awaitState("hand", "running", T);
            assertEquals("not-approved", h.post("/apps/hand/update/apply?version=1.0.1").str("code"));

            assertEquals(202, h.post("/apps/hand/stop").status());
            h.awaitState("hand", "stopped", T);
            Process q = runByHand(home, jar, port);
            Res again = h.rawPost("127.0.0.1", "/register", body("hand", q.pid(), home, jar, port));
            assertEquals("jar-mismatch", again.str("code"), "the launcher now runs the copy in versions/");
            assertTrue(String.valueOf(again.body().get("jar")).replace('\\', '/').endsWith("versions/1.0.0/hand-1.0.0.jar"));
        }
    }

    /** DESIGN §9.8.2 — 사람이 쓴 설정 앱을 런처보다 먼저 손으로 띄웠다: 런처는 또 띄우지 않고, 그 앱의 등록 요청으로 붙는다. */
    @Test
    void aHandWrittenAppStartedFirstByHandIsJoinedNotStartedTwice() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            int port = LauncherHarness.freePort();
            Path home = h.app("svc", "jar.path", "svc-1.0.0.jar", "env.STUB_PORT", String.valueOf(port),
                    "health.url", "http://127.0.0.1:" + port + "/health", "health.interval", "100ms",
                    "shutdown.url", "http://127.0.0.1:" + port + "/shutdown");
            Path jar = StubJars.write(home.resolve("svc-1.0.0.jar"), "1.0.0");
            Process p = runByHand(home, jar, port);

            h.start();
            Map<String, Object> m = h.awaitState("svc", "offline", T);
            assertTrue(String.valueOf(m.get("reason")).contains("already answering"), String.valueOf(m.get("reason")));
            assertTrue(Files.notExists(home.resolve("logs")) || Files.list(home.resolve("logs")).findAny().isEmpty(),
                    "the launcher did not start a second copy");
            assertTrue(p.isAlive());
            Res start = h.post("/apps/svc/start");
            assertEquals(409, start.status());
            assertEquals("already-answering", start.str("code"));

            // 그 앱이 등록 요청을 보낸다 — 런처가 띄울 jar 와 같으므로 붙는다(새로 실행하는 것은 없다)
            Res r = h.rawPost("127.0.0.1", "/register", body("svc", p.pid(), home, jar, port));
            assertEquals(200, r.status(), String.valueOf(r.body()));
            assertEquals("adopted", r.str("result"));
            assertEquals(64, r.str("token").length());
            Map<String, Object> watched = h.awaitState("svc", "running", T);
            assertEquals(p.pid(), ((Number) watched.get("pid")).longValue());
            assertEquals("config", watched.get("origin"));
            assertEquals("already-running", h.rawPost("127.0.0.1", "/register", body("svc", p.pid(), home, jar, port)).str("code"));

            // 붙은 뒤로는 사람이 쓴 설정 그대로 — 죽으면 런처가 다시 띄운다
            p.destroyForcibly().waitFor();
            long next = ((Number) h.await("svc", x -> "running".equals(x.get("state")) && x.get("pid") != null
                    && ((Number) x.get("pid")).longValue() != p.pid(), T, "to be restarted by the launcher").get("pid")).longValue();
            assertNotEquals(p.pid(), next);
            assertTrue(Files.list(home.resolve("logs")).findAny().isPresent(), "now the launcher runs it");
        }
    }

    @Test
    void registrationRulesAndConflicts() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            Path manual = h.app("manual", "jar.path", "m.jar", "start.on-launcher-start", "false");
            h.start();
            Path home = Files.createDirectories(tmp.resolve("by-hand/app"));
            Path jar = StubJars.write(home.resolve("hand-1.0.0.jar"), "1.0.0");
            int port = LauncherHarness.freePort();
            Process p = runByHand(home, jar, port);

            assertEquals(403, h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), home, jar, port), "Origin", "http://evil.example").status());
            assertEquals(415, h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), home, jar, port), "Content-Type", "text/plain").status());
            assertEquals(400, h.rawPost("127.0.0.1", "/register", "{\"id\":\"Bad Id\"}").status());

            Res known = h.rawPost("127.0.0.1", "/register", body("manual", p.pid(), manual, jar, port));
            assertEquals(200, known.status(), String.valueOf(known.body()));
            assertEquals("known", known.str("result"));
            assertNull(known.body().get("token"));
            assertEquals("home-taken", h.rawPost("127.0.0.1", "/register", body("other", p.pid(), manual, jar, port)).str("code"));

            assertEquals(201, h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), home, jar, port)).status());
            assertEquals("id-taken", h.rawPost("127.0.0.1", "/register", body("hand", p.pid(), tmp, jar, port)).str("code"));
            assertEquals(1, h.get("/apps").body().get("apps") instanceof List<?> l ? l.stream().filter(a -> String.valueOf(a).contains("id=hand")).count() : 0);
        }
    }

    @Test
    void newRegistrationsAreLimitedAndCanBeTurnedOff() throws Exception {
        try (LauncherHarness h = new LauncherHarness(tmp)) {
            h.start();
            Path missing = tmp.resolve("nowhere");
            for (int i = 0; i < 5; i++) {
                assertEquals(400, h.rawPost("127.0.0.1", "/register", body("app" + i, 1, missing.resolve("h" + i), missing.resolve("a.jar"), 1)).status());
            }
            assertEquals(429, h.rawPost("127.0.0.1", "/register", body("app9", 1, missing.resolve("h9"), missing.resolve("a.jar"), 1)).status());
        }
        try (LauncherHarness h = new LauncherHarness(tmp.resolve("off")).launcher("register.enabled", "false")) {
            Files.createDirectories(h.home);
            h.start();
            assertEquals("register-disabled", h.rawPost("127.0.0.1", "/register", "{\"id\":\"x\"}").str("code"));
        }
    }

    @Test
    void anAppOnAnotherPcRegistersAsARemoteApp() throws Exception {
        PauseAndRemoteScenarioTest.pretendRemoteIsAnotherPc();
        try (FakeRemoteApp app = PauseAndRemoteScenarioTest.fakeRemoteOrSkip(); LauncherHarness h = new LauncherHarness(tmp)) {
            h.start();
            int port = app.server.getAddress().getPort();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", "far");
            m.put("version", "2.0.0");
            m.put("home", "C:/apps/far");
            m.put("healthUrl", "http://127.0.0.1:" + port + "/health");
            m.put("shutdownUrl", "http://127.0.0.1:" + port + "/shutdown");
            m.put("github", Map.of("repo", "owner/far", "apply", "auto"));
            String json = Json.write(m);

            assertEquals("remote-disabled", h.rawPost(PauseAndRemoteScenarioTest.REMOTE, "/register", json).str("code"),
                    "register.remote is off by default");
        }
        Networks.useForTests(null);
        PauseAndRemoteScenarioTest.pretendRemoteIsAnotherPc();
        try (FakeRemoteApp app = PauseAndRemoteScenarioTest.fakeRemoteOrSkip();
             LauncherHarness h = new LauncherHarness(tmp.resolve("on")).launcher("register.remote", "true")) {
            Files.createDirectories(h.home);
            h.start();
            int port = app.server.getAddress().getPort();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", "far");
            m.put("version", "2.0.0");
            m.put("home", "C:/apps/far");
            m.put("healthUrl", "http://127.0.0.1:" + port + "/health");
            m.put("shutdownUrl", "http://127.0.0.1:" + port + "/shutdown");
            m.put("github", Map.of("repo", "owner/far", "apply", "auto"));
            String json = Json.write(m);

            Res r = h.rawPost(PauseAndRemoteScenarioTest.REMOTE, "/register", json);
            assertEquals(201, r.status(), String.valueOf(r.body()));
            assertEquals(true, r.body().get("remote"));
            assertTrue(String.valueOf(r.body().get("warnings")).contains("update-apply-ignored"));
            String file = Files.readString(h.home.resolve("apps/far.properties"));
            assertTrue(file.contains("run.type=remote") && file.contains("remote.host=" + PauseAndRemoteScenarioTest.REMOTE), file);
            assertTrue(file.contains("health.url=http://" + PauseAndRemoteScenarioTest.REMOTE + ":" + port + "/health"), file);
            assertTrue(file.contains("update.apply=manual"), file);
            Map<String, Object> st = h.awaitState("far", "running", T);
            assertEquals("2.0.0", st.get("version"));

            String token = r.str("token");
            assertEquals(200, h.call("GET", "/apps/far/update", token).status(), "a remote token may read its update status");
            assertEquals(403, h.call("POST", "/apps/far/update/check", token).status(), "but nothing else");
            assertEquals(403, h.call("POST", "/apps/far/restart", token).status());

            Res again = h.rawPost(PauseAndRemoteScenarioTest.REMOTE, "/register", json);
            assertEquals("adopted", again.str("result"), String.valueOf(again.body()));
            assertEquals(401, h.call("GET", "/apps/far/update", token).status(), "the old token is gone");
            assertEquals("id-taken", h.rawPost("127.0.0.1", "/register", body("far", 1, tmp, tmp.resolve("x.jar"), 1)).str("code"));
        }
    }
}
