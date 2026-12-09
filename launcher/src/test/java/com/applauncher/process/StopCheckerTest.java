package com.applauncher.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** DESIGN §7.3 · §7.6 — ready:true 만 진행, 그 밖은 "아직 안 됨". */
class StopCheckerTest {

    @Test
    void onlyAnExplicitTrueIsReady() {
        assertTrue(StopChecker.parse("{\"ready\":true}").ready());
        StopChecker.Answer busy = StopChecker.parse("{\"ready\":false,\"reason\":\"indexing (3 left)\"}");
        assertFalse(busy.ready());
        assertEquals("indexing (3 left)", busy.reason());
        assertFalse(StopChecker.parse("{\"ready\":\"true\"}").ready(), "a string is not true");
        assertFalse(StopChecker.parse("{}").ready());
        assertFalse(StopChecker.parse("[true]").ready());
        assertFalse(StopChecker.parse("ready").ready());
        String longReason = "x".repeat(500);
        assertEquals(StopChecker.MAX_REASON + 1, StopChecker.parse("{\"ready\":false,\"reason\":\"" + longReason + "\"}").reason().length());
    }

    @Test
    void sendsTheTokenAndTheVersionAndTreatsErrorsAsNotReady() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        srv.createContext("/ok", ex -> {
            seen.set(ex.getRequestHeaders().getFirst("X-Launcher-Token") + " " + ex.getRequestURI().getQuery());
            byte[] b = "{\"ready\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.createContext("/err", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            assertTrue(StopChecker.ask(URI.create(base + "/ok"), "1.2.0", "tok", Duration.ofSeconds(3)).ready());
            assertEquals("tok toVersion=1.2.0", seen.get());
            StopChecker.Answer e = StopChecker.ask(URI.create(base + "/err"), "1.2.0", "tok", Duration.ofSeconds(3));
            assertFalse(e.ready());
            assertTrue(e.reason().contains("500"), e.reason());
        } finally {
            srv.stop(0);
        }
        assertFalse(StopChecker.ask(URI.create("http://127.0.0.1:1/x"), "1", null, Duration.ofSeconds(1)).ready(), "connection refused");
    }
}
