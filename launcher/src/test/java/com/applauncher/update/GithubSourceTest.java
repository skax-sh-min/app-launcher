package com.applauncher.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.util.Jars;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GitHub 소스 — 비공개 저장소(토큰)는 API 주소로 받고, 리다이렉트된 파일 저장소(CDN)에는 토큰을 보내지 않는다. 가짜 GitHub 하나를
 * {@code 127.0.0.1}(API) 과 {@code localhost}(CDN) 두 이름으로 부른다.
 */
class GithubSourceTest {

    private static final String TOKEN = "ghp_test";
    private static final byte[] JAR = "not really a jar, but bytes".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tmp;

    private HttpServer srv;
    private String api;
    private final List<String> cdnAuth = new CopyOnWriteArrayList<>();
    private final List<String> apiAuth = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startFakeGithub() throws Exception {
        srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        int port = srv.getAddress().getPort();
        api = "http://127.0.0.1:" + port;
        String cdn = "http://localhost:" + port;
        String sha = Jars.sha256(Files.write(tmp.resolve("payload"), JAR)) + "  app-1.2.0.jar\n";
        srv.createContext("/repos/owner/repo/releases/latest", ex -> {
            apiAuth.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 404, "{\"message\":\"Not Found\"}");      // 비공개 저장소는 토큰 없이 404
                return;
            }
            reply(ex, 200, "{\"tag_name\":\"v1.2.0\",\"draft\":false,\"prerelease\":false,\"body\":\"notes\",\"assets\":["
                    + asset(1, "app-1.2.0.jar", JAR.length) + "," + asset(2, "app-1.2.0.jar.sha256", sha.length()) + "]}");
        });
        srv.createContext("/repos/owner/repo/releases/assets/", ex -> {
            apiAuth.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            boolean ok = ("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))
                    && "application/octet-stream".equals(ex.getRequestHeaders().getFirst("Accept"));
            if (!ok) {
                reply(ex, 404, "{\"message\":\"Not Found\"}");
                return;
            }
            String id = ex.getRequestURI().getPath().replaceAll(".*/", "");
            String to = id.equals("9") ? "http://example.invalid/x" : cdn + "/cdn/" + id;
            ex.getResponseHeaders().set("Location", to);
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        srv.createContext("/cdn/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            cdnAuth.add(String.valueOf(auth));
            if (auth != null) {
                reply(ex, 400, "Only one auth mechanism allowed");    // S3 의 서명된 주소처럼
                return;
            }
            if (ex.getRequestURI().getPath().endsWith("/7")) {   // 헤더와 조금만 보내고 멈추는 서버
                ex.sendResponseHeaders(200, 1000);
                OutputStream out = ex.getResponseBody();
                out.write(new byte[10]);
                out.flush();
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ex.close();
                return;
            }
            boolean jar = ex.getRequestURI().getPath().endsWith("/1");
            byte[] b = jar ? JAR : sha.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(b);
            }
        });
        srv.start();
    }

    @AfterEach
    void stop() {
        srv.stop(0);
    }

    private String asset(int id, String name, int size) {
        return "{\"name\":\"" + name + "\",\"state\":\"uploaded\",\"size\":" + size + ",\"url\":\"" + api
                + "/repos/owner/repo/releases/assets/" + id + "\",\"browser_download_url\":\"https://github.com/owner/repo/releases/download/v1.2.0/"
                + name + "\"}";
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    private AppConfig cfg(String repo) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "app");
        m.put("home", tmp.resolve("home").toString().replace('\\', '/'));
        m.put("health.url", "http://127.0.0.1:1/health");
        m.put("update.source", "github");
        m.put("update.github.repo", repo);
        m.put("update.github.api-base", api);
        m.put("update.github.token-env", "MY_GH_TOKEN");
        return AppConfigParser.parse(m, "app", tmp).config();
    }

    private static Function<String, String> env(String token) {
        return name -> name.equals("MY_GH_TOKEN") ? token : null;
    }

    @Test
    void aPrivateReleaseIsDownloadedThroughTheApiWithoutSendingTheTokenToTheCdn() throws Exception {
        GithubSource src = new GithubSource(cfg("owner/repo"), env(TOKEN));
        Release r = src.latest().orElseThrow();
        assertEquals("1.2.0", r.version().toString());
        assertEquals(api + "/repos/owner/repo/releases/assets/1", r.jar());

        Path jar = tmp.resolve("staging/app-1.2.0.jar");
        Path sha = tmp.resolve("staging/app-1.2.0.jar.sha256");
        src.download(r, jar, sha, 1 << 20);
        assertArrayEquals(JAR, Files.readAllBytes(jar));
        assertEquals(Jars.sha256(jar), Jars.readChecksumFile(sha));
        assertEquals(List.of("null", "null"), cdnAuth, "the CDN must not see the token");
        assertTrue(apiAuth.stream().allMatch(("Bearer " + TOKEN)::equals), apiAuth.toString());
    }

    @Test
    void aDownloadThatStallsAfterTheHeadersIsCut() throws Exception {
        GithubSource src = new GithubSource(cfg("owner/repo"), env(TOKEN)).withDownloadIdle(Duration.ofMillis(500));
        Release r = src.latest().orElseThrow();
        Release stalling = new Release(r.version(), r.jarName(), api + "/repos/owner/repo/releases/assets/7", r.checksum(), 1000, "");
        Path jar = tmp.resolve("staging/app-1.2.0.jar");
        long t0 = System.nanoTime();
        IOException e = assertThrows(IOException.class, () -> src.download(stalling, jar, tmp.resolve("staging/app-1.2.0.jar.sha256"), 1 << 20));
        long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        assertTrue(e.getMessage().contains("no data for 500ms"), e.getMessage());
        assertTrue(ms < 2500, "cut after " + ms + "ms, not when the server gave up");
        assertFalse(Files.exists(jar));
        assertFalse(Files.exists(tmp.resolve("staging/app-1.2.0.jar.part")));
    }

    @Test
    void withoutATokenAPrivateRepositoryExplainsWhatIsMissing() {
        GithubSource src = new GithubSource(cfg("owner/repo"), env(null));
        IOException e = assertThrows(IOException.class, src::latest);
        assertTrue(e.getMessage().contains("update.github.token-env"), e.getMessage());
    }

    @Test
    void redirectsGoOnlyToTheApiHostAndTheAllowedDownloadHosts() {
        GithubSource src = new GithubSource(cfg("owner/repo"), env(TOKEN));
        // 기본 허용: github.com, *.githubusercontent.com (+ API 호스트)
        assertTrue(src.redirectAllowed(java.net.URI.create("https://github.com/owner/repo/releases/download/v1/x.jar")));
        assertTrue(src.redirectAllowed(java.net.URI.create("https://objects.githubusercontent.com/abc")));
        assertTrue(src.redirectAllowed(java.net.URI.create("https://release-assets.githubusercontent.com/abc")));
        assertFalse(src.redirectAllowed(java.net.URI.create("https://evil.example/x.jar")));
        assertFalse(src.redirectAllowed(java.net.URI.create("https://githubusercontent.com.evil.example/x")));
        assertFalse(src.redirectAllowed(java.net.URI.create("https://evilgithubusercontent.com/x")));
        assertFalse(src.redirectAllowed(java.net.URI.create("http://objects.githubusercontent.com/abc")), "https only");

        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "app");
        m.put("home", tmp.resolve("home").toString().replace('\\', '/'));
        m.put("health.url", "http://127.0.0.1:1/health");
        m.put("update.source", "github");
        m.put("update.github.repo", "owner/repo");
        m.put("update.github.download-hosts", "files.example.com, *.cdn.example.net");
        GithubSource custom = new GithubSource(AppConfigParser.parse(m, "app", tmp).config(), env(null));
        assertTrue(custom.redirectAllowed(java.net.URI.create("https://api.github.com/x")), "the API host is always allowed");
        assertTrue(custom.redirectAllowed(java.net.URI.create("https://files.example.com/x")));
        assertTrue(custom.redirectAllowed(java.net.URI.create("https://eu.cdn.example.net/x")));
        assertFalse(custom.redirectAllowed(java.net.URI.create("https://objects.githubusercontent.com/x")), "the list replaces the default");

        m.put("update.github.download-hosts", "*");
        assertThrows(com.applauncher.config.ConfigException.class, () -> AppConfigParser.parse(m, "app", tmp));
    }

    @Test
    void repositoryNamesIgnoreCaseAndRedirectsMustStayOnHttpsOrTheTestServer() throws Exception {
        GithubSource src = new GithubSource(cfg("Owner/Repo"), env(TOKEN));
        assertTrue(src.allowed(api + "/repos/owner/repo/releases/assets/1"));
        assertTrue(src.allowed("https://github.com/OWNER/REPO/releases/download/v1/x.jar"));
        assertFalse(src.allowed("https://github.com/other/repo/releases/download/v1/x.jar"));
        assertFalse(src.allowed("https://github.com/owner/repo/releases/download/../../x"));

        Release r = new GithubSource(cfg("owner/repo"), env(TOKEN)).latest().orElseThrow();
        Release offsite = new Release(r.version(), r.jarName(), api + "/repos/owner/repo/releases/assets/9", r.checksum(), r.size(), "");
        IOException e = assertThrows(IOException.class, () -> src.download(offsite, tmp.resolve("j"), tmp.resolve("s"), 1 << 20));
        assertTrue(e.getMessage().contains("refusing to follow a redirect"), e.getMessage());
    }
}
