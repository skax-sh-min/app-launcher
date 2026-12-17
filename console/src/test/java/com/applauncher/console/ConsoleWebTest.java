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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 진짜 콘솔(내장 Tomcat)을 시험용 런처 API 앞에 띄워 브라우저처럼 부른다 — DESIGN §9.7. 요청은 루프백(런처 PC)에서 온다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleWebTest {

    private static FakeLauncher launcher;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path home = Files.createTempDirectory("console-test-launcher");
        launcher = new FakeLauncher(home);
        r.add("console.launcher-home", home::toString);
    }

    @AfterAll
    static void stop() {
        launcher.stop();
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    private static final String HEALTH = "{\"url\":\"http://127.0.0.1:8080/health\",\"lastAt\":\"2026-12-17T01:00:00Z\",\"lastOk\":true,"
            + "\"lastMillis\":12,\"lastError\":null,\"consecutiveFailures\":0}";
    private static final String RAG = "{\"id\":\"rag-agent\",\"state\":\"running\",\"reason\":\"started (pid 42)\",\"since\":\"2026-12-17T00:00:00Z\","
            + "\"pid\":42,\"version\":\"0.5.6\",\"enabled\":true,\"origin\":\"config\",\"approved\":true,\"remoteHost\":null,\"health\":" + HEALTH
            + ",\"dependsOn\":[\"chroma\"],\"waitingFor\":[],\"updateSource\":\"github\",\"updateAvailable\":true,\"latestVersion\":\"0.5.7\","
            + "\"updating\":false,\"newField\":1";

    @BeforeEach
    void answers() {
        launcher.seen.clear();
        launcher.answer("GET /launcher", 200, "{\"version\":\"0.2.0\",\"startedAt\":\"2026-12-17T00:00:00Z\",\"configErrors\":{},"
                + "\"features\":[\"config-api\"]}");
        launcher.answer("GET /apps", 200, "{\"apps\":[" + RAG + ",\"restartNeeded\":true,\"requiredBy\":[]},"
                + "{\"id\":\"chroma\",\"state\":\"stopped\",\"reason\":\"\",\"version\":\"1.0.2\",\"approved\":true,\"updateSource\":\"none\","
                + "\"dependsOn\":[],\"requiredBy\":[\"rag-agent\"]},"
                + "{\"id\":\"legacy\",\"state\":\"config-error\",\"reason\":\"depends-on: no app named 'nope'\"}]}");
        launcher.answer("GET /apps/rag-agent", 200, RAG + ",\"restartNeeded\":[\"java.opts\"],\"requiredBy\":[],\"home\":\"C:/apps/rag\","
                + "\"crashesInWindow\":0,\"restartAt\":null,\"logFile\":\"C:/apps/rag/logs/stdout-1.log\",\"update\":{\"source\":\"github\","
                + "\"current\":\"0.5.6\",\"latest\":\"0.5.7\",\"available\":true,\"checkedAt\":\"2026-12-17T00:30:00Z\"}}");
        launcher.answer("GET /apps/legacy", 200, "{\"id\":\"legacy\",\"state\":\"config-error\",\"reason\":\"depends-on: no app named 'nope'\"}");
        launcher.answer("GET /apps/rag-agent/logs?tail=200", 200, "{\"file\":\"C:/apps/rag/logs/stdout-1.log\",\"lines\":[\"started\",\"<b>not html</b>\"]}");
        launcher.answer("POST /apps/rag-agent/restart", 202, "{\"code\":\"accepted\",\"message\":\"restarting rag-agent\"}");
        launcher.answer("POST /apps/chroma/stop", 409, "{\"code\":\"has-running-dependents\",\"message\":\"chroma is required by running apps\","
                + "\"dependents\":[\"rag-agent\"]}");
        launcher.answer("POST /apps/rag-agent/start", 409, "{\"code\":\"not-approved\",\"message\":\"not approved\"}");
        updateAndApprovalAnswers(launcher);
    }

    /** 업데이트 중인 rag-agent, 승인 대기 앱 hand — {@link ApproveFromLanTest} 도 쓴다. */
    static void updateAndApprovalAnswers(FakeLauncher l) {
        l.answer("GET /apps/rag-agent/update", 200, "{\"appId\":\"rag-agent\",\"source\":\"github\",\"current\":\"0.5.6\","
                + "\"latest\":\"0.5.7\",\"available\":true,\"notes\":\"- <script>x</script> fixed\",\"checkedAt\":\"2026-12-17T00:30:00Z\","
                + "\"checkError\":null,\"job\":{\"version\":\"0.5.7\",\"stage\":\"waiting-stop\",\"waitingSince\":\"2026-12-17T00:31:00Z\","
                + "\"waitReason\":\"indexing 3 files\",\"waitDeadline\":null},\"lastResult\":{\"status\":\"rolled-back\",\"version\":\"0.5.5\","
                + "\"from\":\"0.5.4\",\"reason\":\"not healthy\",\"at\":\"2026-12-16T00:00:00Z\",\"backup\":\"C:/b/1\",\"restore\":\"ok\","
                + "\"hook.pre-update\":\"ok\"},\"canCheck\":false,\"canApply\":false}");
        l.answer("POST /apps/rag-agent/update/check", 200, "{\"code\":\"ok\",\"message\":\"checked\",\"update\":{\"current\":\"0.5.6\","
                + "\"latest\":\"0.5.7\",\"available\":true,\"checkError\":null}}");
        l.answer("POST /apps/rag-agent/update/apply?version=0.5.7&force=true", 202, "{\"code\":\"accepted\",\"message\":\"updating\"}");
        l.answer("POST /apps/rag-agent/update/cancel", 409, "{\"code\":\"not-waiting\",\"message\":\"nothing to cancel\"}");
        l.answer("GET /apps/hand", 200, "{\"id\":\"hand\",\"state\":\"running\",\"reason\":\"\",\"approved\":false,\"origin\":\"registered\","
                + "\"updateSource\":\"none\",\"dependsOn\":[],\"requiredBy\":[],\"restartNeeded\":[]}");
        l.answer("GET /apps/hand/approve", 200, "{\"code\":\"ok\",\"message\":\"m\",\"app\":{\"id\":\"hand\",\"approved\":false,"
                + "\"home\":\"C:/hand\",\"jar\":\"C:/hand/hand-1.0.0.jar\",\"jarBytes\":2097152,\"jarSha256\":\"ab12\",\"jarOwner\":\"PC\\\\me\","
                + "\"javaBin\":\"C:/jdk/bin/java.exe\",\"javaOpts\":[\"-Xmx64m\"],\"args\":[],\"warnings\":[\"C:/hand can be changed by Users\"]}}");
        l.answer("POST /apps/hand/approve", 200, "{\"code\":\"ok\",\"message\":\"approved hand\"}");
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).POST(HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 페이지를 읽어 세션을 만들고 레이아웃의 CSRF 토큰을 꺼낸다. */
    private String csrf() throws Exception {
        Matcher m = Pattern.compile("name=\"_csrf\" content=\"([^\"]+)\"").matcher(get("/").body());
        assertTrue(m.find(), "the layout carries the CSRF token");
        return m.group(1);
    }

    @Test
    void theDashboardListsTheAppsWithStateVersionsAndConfigErrors() throws Exception {
        HttpResponse<String> r = get("/");
        assertEquals(200, r.statusCode());
        String b = r.body();
        assertTrue(b.contains("rag-agent") && b.contains("chroma"), b);
        assertTrue(b.contains("0.5.7"), "latest version shown");
        assertTrue(b.contains("재시작 필요"), "restart badge");
        assertTrue(b.contains("설정 오류") && b.contains("legacy"), "config errors above the table");
        assertTrue(b.contains("런처 PC"), "the request came from loopback");
        assertTrue(b.contains("/webjars/htmx.org/2.0.11/dist/htmx.min.js"), "version-less webjar paths resolve");
        assertTrue(r.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"));
        assertEquals("DENY", r.headers().firstValue("X-Frame-Options").orElse(""));
        assertTrue(r.headers().allValues("Vary").stream().anyMatch(v -> v.contains("HX-Request")));
        assertTrue(launcher.seen.stream().allMatch(s -> ("Bearer " + FakeLauncher.TOKEN).equals(s.auth())));
        assertFalse(b.contains(FakeLauncher.TOKEN), "the admin token never reaches the browser");

        assertEquals(200, get("/webjars/htmx.org/dist/htmx.min.js").statusCode());
    }

    @Test
    void htmxGetsOnlyTheLiveFragmentAndFiltersStick() throws Exception {
        String b = get("/?state=update", "HX-Request", "true").body();
        assertTrue(b.trim().startsWith("<div id=\"live\""), b);
        assertFalse(b.contains("<html"));
        assertTrue(b.contains("hx-get=\"/?state=update\""), "polling keeps the filter");
        assertTrue(b.contains("href=\"/apps/rag-agent/overview\"") && !b.contains("href=\"/apps/chroma/overview\""), "only apps with an update");
    }

    @Test
    void writesNeedTheCsrfTokenAndAStaleTokenRefreshesThePage() throws Exception {
        HttpResponse<String> r = post("/apps/rag-agent/restart", "HX-Request", "true");
        assertEquals(403, r.statusCode());
        assertEquals("true", r.headers().firstValue("HX-Refresh").orElse(""));
        assertTrue(launcher.seen.stream().noneMatch(s -> s.method().equals("POST")), "nothing reached the launcher");
    }

    @Test
    void anActionReachesTheLauncherAndAnswersWithAToast() throws Exception {
        String token = csrf();
        HttpResponse<String> r = post("/apps/rag-agent/restart", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertEquals(200, r.statusCode(), r.body());
        String trig = r.headers().firstValue("HX-Trigger").orElse("");
        assertTrue(trig.contains("\"toast\"") && trig.contains("success") && trig.contains("apps-changed"), trig);
        FakeLauncher.Seen s = launcher.seen.stream().filter(x -> x.method().equals("POST")).findFirst().orElseThrow();
        assertEquals("/apps/rag-agent/restart", s.path());
        assertEquals("127.0.0.1", s.actor());

        HttpResponse<String> refused = post("/apps/rag-agent/start", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertEquals(200, refused.statusCode(), "a refusal is a toast, not an error status");
        assertTrue(refused.headers().firstValue("HX-Trigger").orElse("").contains("\\uc2b9\\uc778"), "Korean text for not-approved, as JSON escapes");
    }

    @Test
    void stoppingAnAppOthersNeedAsksInAModal() throws Exception {
        HttpResponse<String> r = post("/apps/chroma/stop", "HX-Request", "true", "X-CSRF-TOKEN", csrf());
        assertEquals(200, r.statusCode());
        assertEquals("#modal", r.headers().firstValue("HX-Retarget").orElse(""));
        assertTrue(r.body().contains("rag-agent") && r.body().contains("cascade=true"), r.body());
    }

    @Test
    void theDetailTabsAndTheirFragments() throws Exception {
        HttpResponse<String> page = get("/apps/rag-agent/overview");
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("java.opts") && page.body().contains("C:/apps/rag"), page.body());

        String header = get("/apps/rag-agent/header", "HX-Request", "true").body();
        assertTrue(header.trim().startsWith("<div id=\"status-header\""), header);
        assertTrue(header.contains("every 10s"), "running is not changing - slow polling");
        assertTrue(header.contains("id=\"launcher-banner\""), "clears the unreachable banner");

        String tab = get("/apps/rag-agent/logs", "HX-Request", "true", "HX-Target", "tab-content").body();
        assertTrue(tab.trim().startsWith("<div id=\"tab-content\""), tab);
        assertTrue(tab.contains("&lt;b&gt;not html&lt;/b&gt;"), "log lines are escaped");

        HttpResponse<String> broken = get("/apps/legacy/overview");
        assertEquals(200, broken.statusCode(), "an app with a configuration error has a page too");
        assertTrue(broken.body().contains("no app named"), broken.body());

        assertEquals(302, get("/apps/rag-agent").statusCode());
        assertEquals(404, get("/apps/rag-agent/__%24%7B7*7%7D__").statusCode(), "unknown tab");
        assertEquals(404, get("/apps/Bad_Id/overview").statusCode());
        assertEquals(404, get("/apps/ghost/overview").statusCode(), "the launcher does not know it");
    }

    @Test
    void theUpdateTabShowsTheJobItsStepsAndTheLastResult() throws Exception {
        String b = get("/apps/rag-agent/update").body();
        assertTrue(b.contains("indexing 3 files") && b.contains("정지 확인"), "waiting-stop with its reason");
        assertTrue(b.contains("update/cancel"), "cancel while waiting for stop-check");
        assertTrue(b.contains("되돌림") && b.contains("C:/b/1") && b.contains("hook.pre-update"), "last result");
        assertTrue(b.contains("&lt;script&gt;x&lt;/script&gt;"), "release notes are text");
        assertFalse(b.contains("update/apply/confirm"), "no apply button while an update runs");
        assertTrue(b.contains("every 2s"), "a running update polls fast");
    }

    @Test
    void checkApplyAndCancelGoToTheLauncher() throws Exception {
        String token = csrf();
        HttpResponse<String> check = post("/apps/rag-agent/update/check", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertTrue(check.headers().firstValue("HX-Trigger").orElse("").contains("0.5.7"), "toast names the new version");

        String modal = get("/apps/rag-agent/update/apply/confirm?version=0.5.7", "HX-Request", "true").body();
        assertTrue(modal.contains("name=\"force\"") && !modal.contains("checked"), "force is a separate, unchecked box");
        assertEquals(400, get("/apps/rag-agent/update/apply/confirm?version=../x").statusCode());

        HttpResponse<String> apply = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/apps/rag-agent/update/apply"))
                .header("HX-Request", "true").header("X-CSRF-TOKEN", token).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("version=0.5.7&force=true")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, apply.statusCode());
        assertTrue(apply.headers().firstValue("HX-Trigger").orElse("").contains("close-modal"));
        assertTrue(launcher.seen.stream().anyMatch(s -> s.path().equals("/apps/rag-agent/update/apply?version=0.5.7&force=true")));

        HttpResponse<String> cancel = post("/apps/rag-agent/update/cancel", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertTrue(cancel.headers().firstValue("HX-Trigger").orElse("").contains("warning"), "a refusal is a warning toast");
    }

    @Test
    void approvalFromTheLauncherPcNeedsTheAppId() throws Exception {
        String tab = get("/apps/hand/approve").body();
        assertTrue(tab.contains("C:/hand/hand-1.0.0.jar") && tab.contains("2.0 MB") && tab.contains("can be changed by Users"), tab);
        assertTrue(tab.contains("data-must-equal=\"hand\""), "the launcher PC gets the form");
        assertTrue(get("/apps/hand/overview").body().contains(">승인</a>"), "the approve tab is listed for a pending app");
        assertFalse(get("/apps/rag-agent/overview").body().contains(">승인</a>"), "not for an approved app");

        String token = csrf();
        HttpResponse<String> wrong = post("/apps/hand/approve?confirm=hnd", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertEquals(200, wrong.statusCode());
        assertTrue(launcher.seen.stream().noneMatch(s -> s.path().equals("/apps/hand/approve") && s.method().equals("POST")));
        HttpResponse<String> ok = post("/apps/hand/approve?confirm=hand", "HX-Request", "true", "X-CSRF-TOKEN", token);
        assertTrue(ok.headers().firstValue("HX-Trigger").orElse("").contains("success"));
        assertTrue(launcher.seen.stream().anyMatch(s -> s.path().equals("/apps/hand/approve") && s.method().equals("POST")));
    }

    @Test
    void theLauncherIntegrationEndpointsStayOnTheirOwnChain() throws Exception {
        // 런처가 부르는 상태 확인 — CSRF 없이, 토큰 없이도 health 는 답한다(연동 라이브러리)
        assertEquals(200, get("/internal/launcher/health").statusCode());
    }
}
