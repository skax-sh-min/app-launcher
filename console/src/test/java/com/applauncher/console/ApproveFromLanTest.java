package com.applauncher.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 승인은 런처 PC 에서만 — {@code console.local-edit=false} 면 루프백도 LAN 과 같다(DESIGN §9.7 ③). 시험은 루프백에서 부르므로 이 설정으로 LAN 을
 * 흉내 낸다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "console.local-edit=false")
class ApproveFromLanTest {

    private static FakeLauncher launcher;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path home = Files.createTempDirectory("console-test-lan");
        launcher = new FakeLauncher(home);
        launcher.answer("GET /launcher", 200, "{\"version\":\"0.2.0\",\"features\":[\"config-api\"]}");
        launcher.answer("GET /apps", 200, "{\"apps\":[]}");
        ConsoleWebTest.updateAndApprovalAnswers(launcher);
        launcher.answer("GET /apps/rag-agent", 200, "{\"id\":\"rag-agent\",\"state\":\"running\",\"approved\":true,\"updateSource\":\"github\","
                + "\"dependsOn\":[],\"requiredBy\":[],\"restartNeeded\":[]}");
        r.add("console.launcher-home", home::toString);
    }

    @AfterAll
    static void stop() {
        launcher.stop();
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    private HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theLanSeesWhatWouldBeApprovedButCannotApprove() throws Exception {
        String tab = send("GET", "/apps/hand/approve").body();
        assertTrue(tab.contains("C:/hand/hand-1.0.0.jar"), "the details are shown");
        assertFalse(tab.contains("data-must-equal"), "no approve form");
        assertTrue(tab.contains("launcher --ctl approve hand"), "how to approve instead");

        Matcher m = Pattern.compile("name=\"_csrf\" content=\"([^\"]+)\"").matcher(tab);
        assertTrue(m.find());
        HttpResponse<String> r = send("POST", "/apps/hand/approve?confirm=hand", "HX-Request", "true", "X-CSRF-TOKEN", m.group(1));
        assertEquals(403, r.statusCode(), "decided by the server, not by the missing form");
        assertEquals("launcher-pc-only", r.headers().firstValue("X-Console-Code").orElse(""));
        assertTrue(r.headers().firstValue("HX-Trigger").orElse("").contains("danger"));
        assertTrue(launcher.seen.stream().noneMatch(s -> s.method().equals("POST")), "nothing reached the launcher");
    }

    @Test
    void theLanSeesNoEnvValuesAndCannotChangeLockedKeys() throws Exception {
        String tab = send("GET", "/apps/rag-agent/config").body();
        assertFalse(tab.contains("s3cr3t"), "env values never reach the LAN - not in fields, not in the raw file");
        assertTrue(tab.contains("env.SECRET=●●●●"));
        assertTrue(tab.matches("(?s).*name=\"v\\.java\\.opts\"[^>]*disabled.*"), "locked fields are disabled");

        Matcher m = Pattern.compile("name=\"_csrf\" content=\"([^\"]+)\"").matcher(tab);
        assertTrue(m.find());
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/apps/rag-agent/config/save"))
                .header("HX-Request", "true").header("X-CSRF-TOKEN", m.group(1)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("etag=x&set.env.SECRET=stolen")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
        assertEquals("launcher-pc-only", r.headers().firstValue("X-Console-Code").orElse(""));

        String check = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/apps/rag-agent/config/check"))
                .header("HX-Request", "true").header("X-CSRF-TOKEN", m.group(1)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("etag=" + java.net.URLEncoder.encode(ConsoleWebTest.ETAG, java.nio.charset.StandardCharsets.UTF_8)
                        + "&v.java.opts=-Xmx9g")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(check.contains("런처 PC 에서만"), check);
        assertTrue(launcher.seen.stream().noneMatch(s -> s.method().equals("PUT")), "nothing reached the launcher");
    }

    @Test
    void theLanMayStillApplyUpdates() throws Exception {
        String b = send("GET", "/apps/rag-agent/update").body();
        assertTrue(b.contains("update/cancel") && b.contains("update/check"), "update work is allowed on the LAN");
    }
}
