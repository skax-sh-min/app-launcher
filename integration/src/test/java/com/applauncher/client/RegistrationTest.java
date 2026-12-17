package com.applauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 자동 등록 클라이언트 — 설정의 출처, 등록하지 않는 경우, 본문, 런처를 못 찾았을 때 다시 하기, 받은 토큰 쓰기(DESIGN §9.6). */
class RegistrationTest {

    private static final String TOKEN = "c".repeat(64);

    @AfterEach
    void reset() {
        Hosts.testView = null;
    }

    /** 시험에서 루프백을 "같은 서브넷의 다른 PC" 로 본다 — 원격 등록은 jar 없이도 되므로 surefire 안에서 시험할 수 있다. */
    private static void loopbackIsAnotherPc() {
        Hosts.testView = a -> a.isLoopbackAddress() ? Hosts.Where.SAME_SUBNET : Hosts.Where.OTHER;
    }

    private static RegistrationSettings settings(String host, int port, String repo) {
        return new RegistrationSettings(true, host, port, "demo", "", List.of(), repo, "", "manual", Duration.ofMillis(100));
    }

    private static LauncherRegistration.Urls urls() {
        return new LauncherRegistration.Urls("http://127.0.0.1:8090/internal/launcher/health", "http://127.0.0.1:8090/internal/launcher/stop-check",
                "http://127.0.0.1:8090/internal/launcher/shutdown");
    }

    @Test
    void settingsFallBackToEnvironmentThenDefaults() {
        RegistrationSettings d = RegistrationSettings.resolve(null, null, 0, null, null, null, null, null, null, null, Map.of());
        assertTrue(d.enabled());
        assertEquals("127.0.0.1", d.host());
        assertEquals(7070, d.port());
        assertEquals("manual", d.updateApply());
        assertEquals(Duration.ofMinutes(1), d.retryInterval());

        Map<String, String> env = Map.of("APP_LAUNCHER_REGISTER", "false", "APP_LAUNCHER_HOST", "192.168.0.10", "APP_LAUNCHER_PORT", "7171",
                "APP_LAUNCHER_REGISTER_ENV", "SERVER_PORT, DATA_DIR", "APP_LAUNCHER_GITHUB_REPO", "owner/app",
                "APP_LAUNCHER_UPDATE_APPLY", "AUTO", "APP_LAUNCHER_APP_ID", "from-env");
        RegistrationSettings e = RegistrationSettings.resolve(null, "", 0, "", "", "", "", "", "", null, env);
        assertFalse(e.enabled());
        assertEquals("192.168.0.10", e.host());
        assertEquals(7171, e.port());
        assertEquals(List.of("SERVER_PORT", "DATA_DIR"), e.envNames());
        assertEquals("owner/app", e.githubRepo());
        assertEquals("auto", e.updateApply());
        assertEquals("from-env", e.appId());

        RegistrationSettings s = RegistrationSettings.resolve(true, "10.0.0.2", 9000, "mine", "", "", "", "", "", null, env);
        assertTrue(s.enabled(), "the app setting wins");
        assertEquals("10.0.0.2", s.host());
        assertEquals(9000, s.port());
        assertEquals("mine", s.appId());
    }

    @Test
    void retriesDoubleTheWaitAndStopAfterFiveAttempts() {
        RegistrationSettings d = RegistrationSettings.resolve(null, null, 0, null, null, null, null, null, null, null, Map.of());
        assertEquals(5, d.retryAttempts());
        assertEquals(List.of(Duration.ofMinutes(1), Duration.ofMinutes(2), Duration.ofMinutes(4), Duration.ofMinutes(8)), d.retryDelays());
        RegistrationSettings once = RegistrationSettings.resolve(null, null, 0, null, null, null, null, null, null, Duration.ofSeconds(10), 1, Map.of());
        assertEquals(List.of(), once.retryDelays(), "1 means: ask once, never again");
        assertEquals(5, RegistrationSettings.resolve(null, null, 0, null, null, null, null, null, null, null, -3, Map.of()).retryAttempts());
    }

    @Test
    void givesUpWhenNoLauncherAnswers() throws Exception {
        loopbackIsAnotherPc();
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer busy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        busy.createContext("/register", ex -> {
            asked.incrementAndGet();
            ex.sendResponseHeaders(503, -1);                 // 받을 수 없다 — 연결 실패와 같이 센다
            ex.close();
        });
        busy.start();
        try {
            RegistrationSettings s = new RegistrationSettings(true, "127.0.0.1", busy.getAddress().getPort(), "demo", "", List.of(), "", "",
                    "manual", Duration.ofMillis(20), 3);
            AtomicReference<LauncherRegistration.Result> answer = new AtomicReference<>();
            LauncherConnection c = new LauncherConnection();
            long t0 = System.nanoTime();
            c.begin(new LauncherRegistration(s, urls(), List.of()), answer::set).join(10_000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertEquals(3, asked.get());
            assertNull(answer.get(), "no answer is handed over");
            assertTrue(ms >= 60, "waited 20ms then 40ms, took " + ms + "ms");
            assertEquals(LauncherConnection.State.NO_LAUNCHER, c.status().state());
            assertEquals(3, c.status().attempts());
        } finally {
            busy.stop(0);
        }
    }

    @Test
    void springApplicationNamesBecomeAppIds() {
        assertEquals("rag-agent", RegistrationSettings.normalizeId("RAG_Agent"));
        assertEquals("my-app-v2", RegistrationSettings.normalizeId(" -My App v2"));
        assertEquals(40, RegistrationSettings.normalizeId("x".repeat(60)).length());
        assertEquals("", RegistrationSettings.normalizeId("---"));
        assertEquals("", RegistrationSettings.normalizeId(null));
    }

    @Test
    void reasonsNotToRegister() {
        assertTrue(new LauncherRegistration(new RegistrationSettings(false, "127.0.0.1", 7070, "demo", "", List.of(), "", "", "manual",
                Duration.ofMinutes(1)), urls(), List.of()).skipReason().contains("turned off"));
        assertTrue(new LauncherRegistration(new RegistrationSettings(true, "127.0.0.1", 7070, "Bad_Id", "", List.of(), "", "", "manual",
                Duration.ofMinutes(1)), urls(), List.of()).skipReason().contains("app id"));
        assertTrue(new LauncherRegistration(settings("launcher.example.com", 7070, ""), urls(), List.of()).skipReason().contains("not this PC"));
        assertTrue(new LauncherRegistration(settings("8.8.8.8", 7070, ""), urls(), List.of()).skipReason().contains("not this PC"));
        // surefire 는 java -jar 로 돌지 않는다 — 같은 PC 의 런처에는 등록하지 않는다
        assertTrue(new LauncherRegistration(settings("127.0.0.1", 7070, ""), urls(), List.of()).skipReason().contains("java -jar"));
        loopbackIsAnotherPc();
        assertNull(new LauncherRegistration(settings("127.0.0.1", 7070, ""), urls(), List.of()).skipReason());
        assertTrue(new LauncherRegistration(settings("127.0.0.1", 7070, ""), new LauncherRegistration.Urls(null, null, null), List.of())
                .skipReason().contains("health URL"));
    }

    @Test
    void aRemoteRegistrationSendsOnlyWhatALauncherOnAnotherPcCanUse() {
        loopbackIsAnotherPc();
        Map<String, Object> body = new LauncherRegistration(settings("127.0.0.1", 7070, "owner/demo"), urls(), List.of("--x")).body();
        assertEquals("demo", body.get("id"));
        assertNotNull(body.get("home"));
        assertEquals("http://127.0.0.1:8090/internal/launcher/health", body.get("healthUrl"));
        assertEquals("http://127.0.0.1:8090/internal/launcher/shutdown", body.get("shutdownUrl"));
        for (String key : List.of("pid", "jar", "javaBin", "javaOpts", "args", "env", "stopCheckUrl")) {
            assertFalse(body.containsKey(key), key + " is not sent to another PC");
        }
        assertEquals(Map.of("repo", "owner/demo", "apply", "manual"), body.get("github"));
    }

    @Test
    void retriesUntilALauncherAnswersThenHandsOverTheToken() throws Exception {
        loopbackIsAnotherPc();
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        CompletableFuture<LauncherRegistration.Result> answer = new CompletableFuture<>();
        AtomicReference<String> sent = new AtomicReference<>();
        LauncherRegistration r = new LauncherRegistration(settings("127.0.0.1", port, ""), urls(), List.of());
        Thread t = r.start(answer::complete);
        assertNotNull(t);
        Thread.sleep(350);                            // 런처가 아직 없다 — 몇 번 연결이 거절된다
        assertFalse(answer.isDone());
        HttpServer launcher = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 4);
        launcher.createContext("/register", ex -> {
            sent.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) + " | " + ex.getRequestHeaders().getFirst("Content-Type"));
            byte[] b = ("{\"code\":\"registered\",\"result\":\"registered\",\"appId\":\"demo\",\"token\":\"" + TOKEN
                    + "\",\"apiUrl\":\"http://127.0.0.1:" + port + "\",\"approved\":null,\"remote\":true,\"warnings\":[\"w1\"]}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        launcher.start();
        try {
            LauncherRegistration.Result res = answer.get(10, TimeUnit.SECONDS);
            assertTrue(res.accepted());
            assertEquals("registered", res.result());
            assertTrue(res.remote());
            assertNull(res.approved());
            assertEquals(List.of("w1"), res.warnings());
            assertFalse(res.toString().contains(TOKEN), "the token is not logged");
            assertTrue(sent.get().contains("\"id\":\"demo\"") && sent.get().endsWith("application/json; charset=utf-8"), sent.get());
        } finally {
            launcher.stop(0);
        }

        // 받은 토큰과 주소를 쓴다 — 엔드포인트 보호와 앱용 API
        LauncherSettings unmanaged = new LauncherSettings(true, "", "", "demo", null);
        LauncherRequestGuard guard = new LauncherRequestGuard(unmanaged);
        assertEquals(LauncherRequestGuard.Decision.NOT_FOUND, guard.check("127.0.0.1", null, TOKEN));
        guard.useRegistration(TOKEN, "192.168.0.10");
        assertEquals(LauncherRequestGuard.Decision.ALLOW, guard.check("127.0.0.1", null, TOKEN));
        assertEquals(LauncherRequestGuard.Decision.ALLOW, guard.check("192.168.0.10", null, TOKEN), "the remote launcher may call");
        assertEquals(LauncherRequestGuard.Decision.FORBIDDEN, guard.check("192.168.0.11", null, TOKEN));
        assertEquals(LauncherRequestGuard.Decision.ALLOW, guard.checkHealth("192.168.0.10", null));
        assertEquals(LauncherRequestGuard.Decision.FORBIDDEN, guard.checkHealth("192.168.0.10", "203.0.113.1"));

        LauncherClient client = new LauncherClient(unmanaged);
        assertEquals(LauncherClient.Mode.UNMANAGED, client.status().mode());
        client.useRegistration("http://8.8.8.8:7070", TOKEN, "demo");
        assertFalse(client.managed(), "an address outside this PC and its subnet is ignored");
        client.useRegistration("http://127.0.0.1:" + port, TOKEN, "demo");
        assertTrue(client.managed());
    }

    @Test
    void answersAreRead() {
        LauncherRegistration.Result refused = LauncherRegistration.parse(409, "{\"code\":\"id-taken\",\"message\":\"used by C:/x\"}");
        assertFalse(refused.accepted());
        assertNull(refused.result());
        assertEquals("id-taken", refused.code());
        LauncherRegistration.Result known = LauncherRegistration.parse(200, "{\"code\":\"known\",\"result\":\"known\",\"token\":null}");
        assertFalse(known.accepted());
        assertEquals("known", known.result());
        assertEquals("bad-answer", LauncherRegistration.parse(502, "<html>").code());
    }
}
