package com.applauncher.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 런처가 멈춰 있을 때 — 화면은 뜨고 "연결할 수 없음" 을 보인다. 폴링은 화면을 그대로 두고 띠만 얹는다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LauncherDownTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path home = Files.createTempDirectory("console-test-down");
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        Files.writeString(home.resolve("launcher.properties"), "api.port=" + closed + "\n");
        Files.writeString(home.resolve("launcher.token"), "x\n");
        r.add("console.launcher-home", home::toString);
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theDashboardSaysTheLauncherIsUnreachable() throws Exception {
        HttpResponse<String> r = get("/");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("런처에 연결할 수 없음") && r.body().contains("연결 안 됨"), r.body());
    }

    @Test
    void pollingKeepsThePageAndAddsABanner() throws Exception {
        HttpResponse<String> r = get("/apps/x/header", "HX-Request", "true");
        assertEquals(200, r.statusCode());
        assertEquals("none", r.headers().firstValue("HX-Reswap").orElse(""));
        assertTrue(r.body().contains("hx-swap-oob=\"true\"") && r.body().contains("런처에 연결할 수 없음"), r.body());
        assertEquals(503, get("/apps/x/overview").statusCode(), "a full page shows the error page");
    }
}
