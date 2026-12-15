package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.util.HttpCalls;
import com.applauncher.util.Json;
import com.applauncher.util.Version;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * GitHub Releases 소스 — {@code GET {api-base}/repos/{repo}/releases/latest}(초안·사전 릴리즈 제외). 규칙은 RAG-Agent
 * {@code UpdateCheckService} 에서 가져왔다: 응답 본문 1MB · 노트 4,000자 상한, 첨부 파일은 업로드가 끝난 것만, 내려받기 주소는
 * {@code https://github.com/{repo}/releases/download/} 아래만. DESIGN §7.3.
 */
public final class GithubSource implements UpdateSource {

    static final int MAX_BODY = 1_048_576;
    static final int MAX_NOTES = 4000;
    /** 릴리즈 조회 하나(응답 전체)의 제한. */
    static final Duration LOOKUP_LIMIT = Duration.ofSeconds(30);

    private final AppConfig cfg;
    private final HttpClient http;

    public GithubSource(AppConfig cfg) {
        this.cfg = cfg;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)    // 첨부 파일은 CDN 으로 넘어간다 — https→http 는 따라가지 않는다
                .build();
    }

    private URI apiBase() {
        return cfg.update().githubApiBase();
    }

    @Override
    public Optional<Release> latest() throws IOException {
        String repo = cfg.update().githubRepo();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(apiBase() + "/repos/" + repo + "/releases/latest"))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "app-launcher");
        String tokenEnv = cfg.update().githubTokenEnv();
        if (!tokenEnv.isEmpty()) {
            String token = System.getenv(tokenEnv);
            if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token.strip());
        }
        HttpResponse<byte[]> res;
        try {
            // 응답 전체를 제한한다 — 본문이 멈추면 확인 스레드가 끝나지 않아 다음 확인도 영영 시작되지 않는다
            res = HttpCalls.send(http, b.GET().build(), HttpCalls.upTo(MAX_BODY + 1), LOOKUP_LIMIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (res.statusCode() == 404) throw new SourceException("no published release in " + repo);
        if (res.statusCode() != 200) throw new SourceException("GitHub answered " + res.statusCode());
        if (res.body().length > MAX_BODY) throw new SourceException("GitHub response is larger than 1MB");
        String body = new String(res.body(), StandardCharsets.UTF_8);
        Map<String, Object> rel;
        try {
            rel = Json.parseObject(body);
        } catch (Json.JsonException e) {
            throw new SourceException("GitHub response is not JSON: " + e.getMessage());
        }
        if (Json.bool(rel, "draft") || Json.bool(rel, "prerelease")) return Optional.empty();
        String tag = Json.str(rel, "tag_name");
        Optional<Version> v = Version.parse(tag);
        if (v.isEmpty()) throw new SourceException("release tag is not a version: " + tag);
        String jarName = cfg.update().githubAsset().replace("{version}", v.get().toString());
        Map<String, Object> jar = asset(rel, jarName);
        Map<String, Object> sha = asset(rel, jarName + ".sha256");
        if (jar == null || sha == null) {
            throw new SourceException("release " + tag + " has no uploaded " + jarName + (jar != null ? ".sha256" : " (+ .sha256)"));
        }
        String jarUrl = Json.str(jar, "browser_download_url");
        String shaUrl = Json.str(sha, "browser_download_url");
        if (!allowed(jarUrl) || !allowed(shaUrl)) throw new SourceException("release asset URL is outside the repository");
        String notes = Json.str(rel, "body");
        if (notes == null) notes = "";
        if (notes.length() > MAX_NOTES) notes = notes.substring(0, MAX_NOTES) + "…";
        return Optional.of(new Release(v.get(), jarName, jarUrl, shaUrl, Json.num(jar, "size", -1), notes));
    }

    private static Map<String, Object> asset(Map<String, Object> rel, String name) {
        for (Object o : Json.list(rel, "assets")) {
            if (o instanceof Map<?, ?> m && name.equals(m.get("name")) && "uploaded".equals(m.get("state"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> a = (Map<String, Object>) m;
                return a;
            }
        }
        return null;
    }

    /** 내려받기 주소 제한. 테스트용 루프백 api-base 면 그 서버 아래도 허용한다. */
    boolean allowed(String url) {
        if (url == null) return false;
        String prefix = "https://github.com/" + cfg.update().githubRepo() + "/releases/download/";
        if (url.startsWith(prefix) && !url.contains("..")) return true;
        URI base = apiBase();
        return "http".equals(base.getScheme()) && url.startsWith(base + "/") && !url.contains("..");
    }

    @Override
    public void download(Release release, Path jarTarget, Path checksumTarget, long maxBytes) throws IOException {
        Files.createDirectories(jarTarget.getParent());
        fetch(release.checksum(), checksumTarget, 4096);
        long limit = release.size() > 0 ? Math.min(release.size(), maxBytes) : maxBytes;
        if (release.size() > maxBytes) throw new IOException("jar is larger than update.max-size-mb");
        fetch(release.jar(), jarTarget, limit);
        if (release.size() > 0 && Files.size(jarTarget) != release.size()) {
            Files.deleteIfExists(jarTarget);
            throw new IOException("downloaded size " + "does not match the release (" + release.size() + " bytes)");
        }
    }

    private void fetch(String url, Path target, long maxBytes) throws IOException {
        if (!allowed(url)) throw new IOException("refusing to download from " + url);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(30))
                .header("User-Agent", "app-launcher").header("Accept", "application/octet-stream").GET().build();
        HttpResponse<InputStream> res = send(req);
        if (res.statusCode() != 200) {
            res.body().close();
            throw new IOException("download of " + url + " answered " + res.statusCode());
        }
        if (!"https".equals(res.uri().getScheme()) && !allowed(res.uri().toString())) {
            res.body().close();
            throw new IOException("download was redirected to a non-https address");
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try (InputStream in = res.body(); OutputStream out = Files.newOutputStream(part)) {
            byte[] buf = new byte[1 << 16];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new IOException("download is larger than expected (" + maxBytes + " bytes)");
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            Files.deleteIfExists(part);
            throw e;
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private HttpResponse<InputStream> send(HttpRequest req) throws IOException {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }
}
