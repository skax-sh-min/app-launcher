package com.applauncher.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.process.HealthChecker;
import com.applauncher.process.StopChecker;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 응답 전체(헤더 + 본문)의 시간 제한 — {@code HttpRequest.timeout()} 은 헤더까지만 막는다. */
class HttpCallsTest {

    private ServerSocket stalling;

    /** 헤더와 본문 두 바이트를 보낸 뒤 본문을 멈춘다(Content-Length 1000) — 10초 뒤에야 끊는다. */
    @BeforeEach
    void startStallingServer() throws Exception {
        stalling = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            while (!stalling.isClosed()) {
                try {
                    Socket s = stalling.accept();
                    Thread t = new Thread(() -> {
                        try (s) {
                            InputStream in = s.getInputStream();
                            in.read(new byte[8192]);
                            OutputStream out = s.getOutputStream();
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n{\""
                                    .getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                            Thread.sleep(10_000);
                        } catch (Exception ignored) {
                            // 끊겼다
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                } catch (Exception e) {
                    return;
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    @AfterEach
    void stopStallingServer() throws Exception {
        stalling.close();
    }

    private URI stalled(String path) {
        return URI.create("http://127.0.0.1:" + stalling.getLocalPort() + path);
    }

    @Test
    void aStalledBodyFailsTheHealthCheckWithinItsTimeout() {
        long t0 = System.nanoTime();
        HealthChecker.Result r = HealthChecker.check(stalled("/health"), Duration.ofMillis(500));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertFalse(r.ok());
        assertTrue(r.error().contains("HttpTimeoutException"), r.error());
        assertTrue(ms < 3_000, "took " + ms + " ms");
    }

    @Test
    void aStalledBodyIsNotReadyWithinTheStopCheckTimeout() {
        long t0 = System.nanoTime();
        StopChecker.Answer a = StopChecker.ask(stalled("/stop-check"), "1.0.0", "tok", Duration.ofMillis(500));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertFalse(a.ready());
        assertTrue(a.reason().contains("HttpTimeoutException"), a.reason());
        assertTrue(ms < 3_000, "took " + ms + " ms");
    }

    @Test
    void sendThrowsATimeoutAndUpToKeepsOnlyThePrefix() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder(stalled("/x")).timeout(Duration.ofSeconds(5)).build();
        assertThrows(HttpTimeoutException.class, () -> HttpCalls.send(client, req, HttpResponse.BodyHandlers.discarding(),
                Duration.ofMillis(300)));

        byte[] big = new byte[200_000];
        Arrays.fill(big, (byte) 'a');
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        srv.createContext("/big", ex -> {
            ex.sendResponseHeaders(200, big.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(big);
            } catch (Exception ignored) {
                // 받는 쪽이 앞부분만 읽고 끊는다
            }
        });
        srv.start();
        try {
            URI u = URI.create("http://127.0.0.1:" + srv.getAddress().getPort() + "/big");
            HttpResponse<byte[]> r = HttpCalls.send(client, HttpRequest.newBuilder(u).build(), HttpCalls.upTo(10), Duration.ofSeconds(5));
            assertEquals(200, r.statusCode());
            assertArrayEquals("aaaaaaaaaa".getBytes(StandardCharsets.US_ASCII), r.body());
            HttpResponse<byte[]> all = HttpCalls.send(client, HttpRequest.newBuilder(u).build(), HttpCalls.upTo(big.length + 1),
                    Duration.ofSeconds(5));
            assertEquals(big.length, all.body().length);
        } finally {
            srv.stop(0);
        }
    }
}
