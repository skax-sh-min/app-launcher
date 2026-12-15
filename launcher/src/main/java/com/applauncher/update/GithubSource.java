package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * GitHub Releases 소스 — {@code GET {api-base}/repos/{repo}/releases/latest}(초안·사전 릴리즈 제외). 규칙은 RAG-Agent
 * {@code UpdateCheckService} 에서 가져왔다: 응답 본문 1MB · 노트 4,000자 상한, 첨부 파일은 업로드가 끝난 것만. DESIGN §7.8.
 *
 * <p>내려받기 — 토큰({@code update.github.token-env})이 없으면 공개 저장소의 {@code browser_download_url}
 * ({@code https://github.com/{repo}/releases/download/} 아래), 있으면 비공개 저장소도 받을 수 있는 API 주소
 * ({@code {api-base}/repos/{repo}/releases/assets/{id}}, {@code Accept: application/octet-stream}). 둘 다 파일 저장소(CDN)로
 * 리다이렉트되므로 리다이렉트는 직접 따라간다: https 로만 가고, 토큰은 API 호스트에만 보낸다(CDN 으로 넘기면 토큰이 새고, 서명된 주소는 두 번째
 * 인증을 거절한다).
 */
public final class GithubSource implements UpdateSource {

    static final int MAX_BODY = 1_048_576;
    static final int MAX_NOTES = 4000;
    /** 릴리즈 조회 하나(응답 전체)의 제한. */
    static final Duration LOOKUP_LIMIT = Duration.ofSeconds(30);
    static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    private final AppConfig cfg;
    private final Function<String, String> env;
    private final HttpClient http;

    public GithubSource(AppConfig cfg) {
        this(cfg, System::getenv);
    }

    /** @param env 환경변수 읽기 — 시험이 토큰을 넣는다 */
    GithubSource(AppConfig cfg, Function<String, String> env) {
        this.cfg = cfg;
        this.env = env;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)      // 직접 따라간다 — follow()
                .build();
    }

    private URI apiBase() {
        return cfg.update().githubApiBase();
    }

    /** 설정한 환경변수의 토큰. 없으면 null(공개 저장소). */
    private String token() {
        String name = cfg.update().githubTokenEnv();
        if (name == null || name.isBlank()) return null;
        String t = env.apply(name);
        return t == null || t.isBlank() ? null : t.strip();
    }

    @Override
    public Optional<Release> latest() throws IOException {
        String repo = cfg.update().githubRepo();
        URI uri = URI.create(apiBase() + "/repos/" + repo + "/releases/latest");
        // 응답 전체를 제한한다 — 본문이 멈추면 확인 스레드가 끝나지 않아 다음 확인도 영영 시작되지 않는다
        HttpResponse<byte[]> res = follow(uri, "application/vnd.github+json", Duration.ofSeconds(20),
                req -> HttpCalls.send(http, req, HttpCalls.upTo(MAX_BODY + 1), LOOKUP_LIMIT));
        if (res.statusCode() == 404) {
            throw new SourceException("no published release in " + repo + (token() == null ? " (a private repository needs update.github.token-env)" : ""));
        }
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
        String jarUrl = downloadUrl(jar);
        String shaUrl = downloadUrl(sha);
        if (!allowed(jarUrl) || !allowed(shaUrl)) throw new SourceException("release asset URL is outside the repository");
        String notes = Json.str(rel, "body");
        if (notes == null) notes = "";
        if (notes.length() > MAX_NOTES) notes = notes.substring(0, MAX_NOTES) + "…";
        return Optional.of(new Release(v.get(), jarName, jarUrl, shaUrl, Json.num(jar, "size", -1), notes));
    }

    /** 토큰이 있으면 API 주소(비공개 저장소도 토큰으로 받는다), 없으면 공개 저장소의 내려받기 주소. */
    private String downloadUrl(Map<String, Object> asset) {
        return token() != null ? Json.str(asset, "url") : Json.str(asset, "browser_download_url");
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

    /**
     * 처음 부르는 내려받기 주소의 제한 — 이 저장소의 {@code https://github.com/{repo}/releases/download/} 또는
     * {@code {api-base}/repos/{repo}/releases/assets/} 아래. 저장소 이름은 대소문자를 가리지 않는다(GitHub 가 그렇다). 테스트용 루프백 api-base 면
     * 그 서버 아래도 허용한다.
     */
    boolean allowed(String url) {
        if (url == null || url.contains("..")) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        String repo = cfg.update().githubRepo().toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://github.com/" + repo + "/releases/download/")) return true;
        if (lower.startsWith((apiBase() + "/repos/" + repo + "/releases/assets/").toLowerCase(Locale.ROOT))) return true;
        URI base = apiBase();
        return "http".equals(base.getScheme()) && url.startsWith(base + "/");
    }

    /** 리다이렉트로 가도 되는 곳 — https, 또는 테스트용 루프백 api-base 일 때의 루프백 http. */
    private boolean redirectAllowed(URI next) {
        if ("https".equals(next.getScheme()) && next.getHost() != null) return true;
        return "http".equals(apiBase().getScheme()) && "http".equals(next.getScheme()) && AppConfigParser.isLoopback(next.getHost());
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
        HttpResponse<InputStream> res = follow(URI.create(url), "application/octet-stream", Duration.ofMinutes(30),
                req -> http.send(req, HttpResponse.BodyHandlers.ofInputStream()));
        if (res.statusCode() != 200) {
            res.body().close();
            throw new IOException("download of " + url + " answered " + res.statusCode());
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

    /** 요청 하나를 보내는 방법 — 본문을 어떻게 받을지는 부르는 쪽이 정한다. */
    @FunctionalInterface
    private interface Exchange<T> {
        HttpResponse<T> send(HttpRequest request) throws IOException, InterruptedException;
    }

    /**
     * {@code uri} 를 부르고 리다이렉트를 직접 따라간다(최대 {@link #MAX_REDIRECTS}번). 토큰은 API 호스트에만 싣는다 — 첨부 파일은 다른 호스트(CDN)의
     * 서명된 주소로 넘어가는데, 거기에 토큰을 보내면 새고 서명된 주소는 두 번째 인증을 거절한다. https 가 아닌 곳으로는 가지 않는다.
     */
    private <T> HttpResponse<T> follow(URI uri, String accept, Duration timeout, Exchange<T> exchange) throws IOException {
        String token = token();
        String apiHost = apiBase().getHost();
        URI at = uri;
        for (int hop = 0; ; hop++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(at).timeout(timeout).GET()
                    .header("Accept", accept).header("User-Agent", "app-launcher");
            if (token != null && apiHost != null && apiHost.equalsIgnoreCase(at.getHost())) b.header("Authorization", "Bearer " + token);
            HttpResponse<T> res;
            try {
                res = exchange.send(b.build());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            if (!REDIRECTS.contains(res.statusCode())) return res;
            if (res.body() instanceof AutoCloseable c) {
                try {
                    c.close();
                } catch (Exception ignored) {
                    // 리다이렉트의 본문은 버린다
                }
            }
            if (hop >= MAX_REDIRECTS) throw new IOException("too many redirects from " + uri);
            String location = res.headers().firstValue("Location").orElseThrow(() -> new IOException("redirect without a Location from " + uri));
            URI next = at.resolve(location);
            if (!redirectAllowed(next)) throw new IOException("refusing to follow a redirect to " + next.getScheme() + "://" + next.getHost());
            at = next;
        }
    }
}
