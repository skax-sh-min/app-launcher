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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** [런처 접속] — 재시도를 그만둔 뒤 · 재시도를 기다리는 중 · 거절된 뒤 지금 다시 묻기, 할 일이 없는 상태(DESIGN §9.8.7). */
class ConnectionTest {

    private static final String TOKEN = "e".repeat(64);
    private static final Duration WAIT = Duration.ofSeconds(10);

    @BeforeEach
    void loopbackIsAnotherPc() {
        // 원격 등록은 java -jar 없이도 된다 — surefire 안에서 시험할 수 있다
        Hosts.testView = a -> a.isLoopbackAddress() ? Hosts.Where.SAME_SUBNET : Hosts.Where.OTHER;
    }

    @AfterEach
    void reset() {
        Hosts.testView = null;
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static LauncherRegistration registration(int port, Duration interval, int attempts) {
        return new LauncherRegistration(new RegistrationSettings(true, "127.0.0.1", port, "demo", "", List.of(), "", "", "manual", interval,
                attempts), new LauncherRegistration.Urls("http://127.0.0.1:8090/health", null, "http://127.0.0.1:8090/shutdown"), List.of());
    }

    /** 가짜 런처 — {@code /register} 에 {@code answer} 를 돌려준다. 받은 요청 수를 센다. */
    private static HttpServer launcher(int port, AtomicInteger asked, AtomicReference<String> answer) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 4);
        s.createContext("/register", ex -> {
            asked.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            String a = answer.get();
            int status = Integer.parseInt(a.substring(0, 3));
            byte[] b = a.substring(4).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    private static String registered() {
        return "201 {\"code\":\"registered\",\"result\":\"registered\",\"appId\":\"demo\",\"token\":\"" + TOKEN
                + "\",\"approved\":null,\"remote\":true,\"warnings\":[]}";
    }

    @Test
    void afterGivingUpTheButtonAsksOnceMore() throws Exception {
        int port = freePort();
        List<LauncherRegistration.Result> answers = new CopyOnWriteArrayList<>();
        LauncherConnection c = new LauncherConnection();
        c.begin(registration(port, Duration.ofMillis(20), 2), answers::add).join(10_000);
        LauncherConnection.Status gaveUp = c.status();
        assertEquals(LauncherConnection.State.NO_LAUNCHER, gaveUp.state());
        assertTrue(gaveUp.canConnect());
        assertEquals("http://127.0.0.1:" + port, gaveUp.launcherUrl());

        // 런처가 나중에 떴다 — 버튼
        AtomicInteger asked = new AtomicInteger();
        HttpServer l = launcher(port, asked, new AtomicReference<>(registered()));
        try {
            LauncherConnection.Status s = c.connect(WAIT);
            assertEquals(LauncherConnection.State.CONNECTED, s.state(), s.message());
            assertEquals(1, s.attempts(), "one request for one press");
            assertFalse(s.canConnect());
            assertEquals(1, answers.size());
            assertEquals(TOKEN, answers.get(0).token());
            assertEquals(LauncherConnection.State.CONNECTED, c.connect(WAIT).state());
            assertEquals(1, asked.get(), "a connected app does not ask again");
        } finally {
            l.stop(0);
        }
    }

    @Test
    void theButtonCutsTheWaitForTheNextRetry() throws Exception {
        int port = freePort();
        LauncherConnection c = new LauncherConnection();
        c.begin(registration(port, Duration.ofMinutes(10), 5), r -> { });
        long t0 = System.nanoTime();
        while (c.status().attempts() < 1 || c.status().nextAttemptAt() == null) {
            assertTrue(System.nanoTime() - t0 < 10_000_000_000L, "the first attempt did not finish");
            Thread.sleep(20);
        }
        LauncherConnection.Status waiting = c.status();
        assertEquals(LauncherConnection.State.CONNECTING, waiting.state());
        assertNotNull(waiting.nextAttemptAt());
        assertTrue(waiting.canConnect());

        AtomicInteger asked = new AtomicInteger();
        HttpServer l = launcher(port, asked, new AtomicReference<>(registered()));
        try {
            LauncherConnection.Status s = c.connect(WAIT);
            assertEquals(LauncherConnection.State.CONNECTED, s.state(), s.message());
            assertEquals(2, s.attempts());
            assertNull(s.nextAttemptAt());
        } finally {
            l.stop(0);
        }
    }

    @Test
    void aRefusalCanBeRetriedAfterTheCauseIsFixed() throws Exception {
        int port = freePort();
        AtomicInteger asked = new AtomicInteger();
        AtomicReference<String> answer = new AtomicReference<>("409 {\"code\":\"id-taken\",\"message\":\"another app uses demo\"}");
        HttpServer l = launcher(port, asked, answer);
        try {
            LauncherConnection c = new LauncherConnection();
            c.begin(registration(port, Duration.ofMillis(20), 5), r -> { }).join(10_000);
            LauncherConnection.Status refused = c.status();
            assertEquals(LauncherConnection.State.REFUSED, refused.state());
            assertEquals("id-taken", refused.code());
            assertEquals("another app uses demo", refused.message());
            assertEquals(1, asked.get(), "a refusal is an answer - no retries");

            answer.set("200 {\"code\":\"known\",\"result\":\"known\",\"appId\":\"demo\",\"message\":\"hand-written\"}");
            assertEquals(LauncherConnection.State.KNOWN, c.connect(WAIT).state());
            answer.set(registered());
            assertEquals(LauncherConnection.State.CONNECTED, c.connect(WAIT).state());
            assertEquals(3, asked.get());
        } finally {
            l.stop(0);
        }
    }

    @Test
    void nothingToDoBeforeReadyWhenManagedOrOff() {
        LauncherConnection c = new LauncherConnection();
        assertEquals(LauncherConnection.State.NOT_READY, c.connect(WAIT).state());
        assertFalse(c.status().canConnect());
        c.markManaged("started by the launcher");
        assertEquals(LauncherConnection.State.MANAGED, c.connect(WAIT).state());
        LauncherConnection off = new LauncherConnection();
        assertNull(off.begin(new LauncherRegistration(new RegistrationSettings(false, "127.0.0.1", 7070, "demo", "", List.of(), "", "",
                "manual", Duration.ofMinutes(1)), new LauncherRegistration.Urls("http://127.0.0.1:8090/health", null, null), List.of()), r -> { }));
        assertEquals(LauncherConnection.State.OFF, off.status().state());
        assertTrue(off.status().message().contains("turned off"));
        assertEquals(LauncherConnection.State.OFF, off.connect(WAIT).state());
    }
    @Test
    void aLostAppRegistersAgainFromTheStart() throws Exception {
        int port = freePort();
        AtomicInteger asked = new AtomicInteger();
        HttpServer l = launcher(port, asked, new AtomicReference<>(registered()));
        try {
            List<LauncherRegistration.Result> answers = new CopyOnWriteArrayList<>();
            LauncherConnection c = new LauncherConnection();
            c.begin(registration(port, Duration.ofMillis(20), 5), answers::add).join(10_000);
            assertEquals(LauncherConnection.State.CONNECTED, c.status().state());
            c.lost("the launcher no longer knows this app");
            long until = System.nanoTime() + 10_000_000_000L;
            while (answers.size() < 2) {
                assertTrue(System.nanoTime() < until, "no second registration");
                Thread.sleep(20);
            }
            assertEquals(LauncherConnection.State.CONNECTED, c.status().state());
            assertEquals(2, asked.get());
        } finally {
            l.stop(0);
        }
        LauncherConnection idle = new LauncherConnection();
        idle.lost("x");
        assertEquals(LauncherConnection.State.NOT_READY, idle.status().state(), "nothing to redo before a registration");
    }
}
