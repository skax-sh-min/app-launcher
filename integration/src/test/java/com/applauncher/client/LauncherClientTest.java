package com.applauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.client.LauncherClient.Mode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@link LauncherClient} — 로컬 HTTP 서버를 런처로 흉내 낸다: 토큰, 캐시, 거절 사유, 런처 없음·설정 오류에서 요청이 나가지 않음. */
class LauncherClientTest {

    private static final String TOKEN = "t".repeat(64);
    private static final String UPDATE_JSON = """
            {"appId":"rag-agent","source":"github","current":"0.5.6","latest":"0.5.7","available":true,
             "notes":"new things","checkedAt":"2026-12-09T00:00:00Z","checkError":null,
             "job":{"version":"0.5.7","stage":"waiting-stop","waitingSince":"2026-12-09T00:00:05Z","waitReason":"indexing","waitDeadline":null},
             "lastResult":{"status":"rolled-back","version":"0.5.5","from":"0.5.4","reason":"unhealthy-timeout","backup":"/b","restore":"ok"},
             "canCheck":true,"canApply":false,"somethingNew":42}""";

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger getCalls = new AtomicInteger();
    private final AtomicReference<Integer> postStatus = new AtomicReference<>(202);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-09T00:00:00Z"));

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            requests.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + auth);
            if (!("Bearer " + TOKEN).equals(auth)) {
                reply(ex, 401, "{\"code\":\"unauthorized\",\"message\":\"missing or wrong bearer token\"}");
                return;
            }
            if (ex.getRequestMethod().equals("GET") && ex.getRequestURI().getPath().equals("/apps/rag-agent/update")) {
                getCalls.incrementAndGet();
                reply(ex, 200, UPDATE_JSON);
                return;
            }
            int s = postStatus.get();
            reply(ex, s, s / 100 == 2 ? "{\"code\":\"accepted\"}" : "{\"code\":\"x\",\"message\":\"refused with " + s + "\"}");
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private LauncherClient client(String url, String token) {
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        return new LauncherClient(new LauncherSettings(true, url, token, "rag-agent", null), clock);
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Test
    void readsTheUpdateStatusAndIgnoresUnknownFields() {
        LauncherClient.Status s = client(url(), TOKEN).status();
        assertEquals(Mode.OK, s.mode());
        assertTrue(s.updateAvailable());
        assertEquals("0.5.7", s.update().latest());
        assertFalse(s.update().canApply());
        assertEquals("waiting-stop", s.update().job().stage());
        assertEquals("indexing", s.update().job().waitReason());
        assertNull(s.update().job().waitDeadline());
        assertEquals("rolled-back", s.update().lastResult().get("status"));
        assertEquals("ok", s.update().lastResult().get("restore"));
        assertEquals(List.of("GET /apps/rag-agent/update Bearer " + TOKEN), requests);
    }

    @Test
    void statusIsCachedForThirtySeconds() {
        LauncherClient c = client(url(), TOKEN);
        c.status();
        now.set(now.get().plus(Duration.ofSeconds(29)));
        c.status();
        assertEquals(1, getCalls.get());
        now.set(now.get().plus(Duration.ofSeconds(2)));
        c.status();
        assertEquals(2, getCalls.get());
    }

    @Test
    void manyCallersAtOnceShareOneLookupWhenTheCacheRunsOut() throws Exception {
        LauncherClient c = client(url(), TOKEN);
        int n = 16;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        try {
            List<java.util.concurrent.Future<LauncherClient.Status>> all = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                all.add(pool.submit(() -> {
                    go.await();
                    return c.status();
                }));
            }
            go.countDown();
            for (var f : all) assertEquals(Mode.OK, f.get(10, java.util.concurrent.TimeUnit.SECONDS).mode());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, getCalls.get(), "only the first caller asks the launcher");
    }

    @Test
    void actionsPostAndReportTheLaunchersReason() {
        LauncherClient c = client(url(), TOKEN);
        LauncherClient.Update old = new LauncherClient.Update("github", "1.0.0", "1.1.0", true, null,
                null, null, null, null, true, true, true);
        assertNull(old.lifecycleOperation(), "the compatibility constructor keeps new fields empty");
        assertEquals(Mode.OK, c.check().mode());
        c.apply("0.5.7");
        c.cancel();
        c.restart();
        c.cancelLifecycle();
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /apps/rag-agent/restart ")));
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /apps/rag-agent/update/check ")));
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /apps/rag-agent/update/apply?version=0.5.7 ")));
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /apps/rag-agent/update/cancel ")));
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /apps/rag-agent/lifecycle/cancel ")));

        postStatus.set(429);
        LauncherException e = assertThrows(LauncherException.class, c::check);
        assertEquals(429, e.status());
        assertTrue(e.getMessage().contains("refused with 429"));

        int before = requests.size();
        assertEquals(400, assertThrows(LauncherException.class, () -> c.apply("0.5.7&x=1")).status());
        assertEquals(before, requests.size(), "a malformed version is not sent");
    }

    @Test
    void withoutALauncherUrlNothingIsSent() {
        LauncherClient c = client("", "");
        assertEquals(Mode.UNMANAGED, c.status().mode());
        assertEquals(409, assertThrows(LauncherException.class, c::check).status());
        LauncherClient off = new LauncherClient(new LauncherSettings(false, url(), TOKEN, "rag-agent", null));
        assertEquals(Mode.OFF, off.status().mode());
        assertTrue(requests.isEmpty());
    }

    @Test
    void nonLoopbackOrTokenlessUrlsAreConfigErrors() {
        // 203.0.113.0/24 는 문서용 대역 — 어느 PC 의 서브넷도 아니다(사설 대역은 시험하는 PC 의 서브넷일 수 있다)
        assertEquals(Mode.CONFIG_ERROR, client("http://203.0.113.5:7070", TOKEN).status().mode());
        assertEquals(Mode.CONFIG_ERROR, client("http://launcher.example.com:7070", TOKEN).status().mode());
        assertEquals(Mode.CONFIG_ERROR, client(url(), "").status().mode());
        assertEquals(Mode.CONFIG_ERROR, new LauncherClient(new LauncherSettings(true, url(), TOKEN, "Bad_Id", null)).status().mode());
        assertTrue(client("http://localhost:" + server.getAddress().getPort(), TOKEN).managed());
        assertTrue(client("http://[::1]:7070", TOKEN).managed());
        assertTrue(requests.isEmpty());
    }

    @Test
    void unreachableOrWrongTokenIsReportedWithoutThrowing() {
        LauncherClient.Status wrong = client(url(), "x".repeat(64)).status();
        assertEquals(Mode.UNREACHABLE, wrong.mode());
        assertTrue(wrong.message().contains("401") && wrong.message().contains("wrong bearer token"), wrong.message());
        server.stop(0);
        assertEquals(Mode.UNREACHABLE, client(url(), TOKEN).status().mode());
    }

    @Test
    void settingsFallBackToTheLaunchersEnvironmentAndHideTheToken() {
        Map<String, String> env = Map.of(LauncherSettings.ENV_URL, "http://127.0.0.1:7070", LauncherSettings.ENV_TOKEN, "secret",
                LauncherSettings.ENV_APP_ID, "md2docu", LauncherSettings.ENV_VERSION, "1.2.3");
        LauncherSettings s = LauncherSettings.resolve(true, "", null, " ", env);
        assertEquals("http://127.0.0.1:7070", s.url());
        assertEquals("secret", s.token());
        assertEquals("md2docu", s.appId());
        assertEquals("1.2.3", s.appVersion());
        assertFalse(s.toString().contains("secret"));
        assertEquals("rag-agent", LauncherSettings.resolve(true, "", "", "rag-agent", env).appId(), "an explicit value wins");
        assertFalse(LauncherSettings.resolve(true, null, null, null, Map.of()).managed());
    }
}
