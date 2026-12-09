package com.applauncher.process;

import com.applauncher.util.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * 정지 확인 — {@code GET <stop-check.url>?toVersion=<v>} 에 {@code {"ready":true|false,"reason":"…"}}. DESIGN §7.3 · §7.6.
 * {@code ready:true} 만 진행이다. 그 밖(거짓, 연결 실패, 2xx 아님, 읽을 수 없는 본문)은 "아직 안 됨" — 판정할 수 없을 때는 멈추지 않는다.
 */
public final class StopChecker {

    static final int MAX_REASON = 200;
    private static final int MAX_BODY = 16_384;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private StopChecker() {
    }

    /** @param reason 사람이 읽을 한 줄 — 앱이 준 사유, 또는 묻지 못한 이유 */
    public record Answer(boolean ready, String reason) {
    }

    public static Answer ask(URI url, String toVersion, String appToken, Duration timeout) {
        try {
            String sep = url.getRawQuery() == null ? "?" : "&";
            URI u = URI.create(url + sep + "toVersion=" + URLEncoder.encode(toVersion == null ? "" : toVersion, StandardCharsets.UTF_8));
            HttpRequest.Builder b = HttpRequest.newBuilder(u).timeout(timeout).GET().header("User-Agent", "app-launcher")
                    .header("Accept", "application/json");
            if (appToken != null) b.header("X-Launcher-Token", appToken);
            HttpResponse<InputStream> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            String body;
            try (InputStream in = res.body()) {
                body = new String(in.readNBytes(MAX_BODY), StandardCharsets.UTF_8);
            }
            if (res.statusCode() / 100 != 2) return new Answer(false, "stop-check answered " + res.statusCode());
            return parse(body);
        } catch (IOException | IllegalArgumentException e) {
            return new Answer(false, "stop-check failed: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Answer(false, "interrupted");
        }
    }

    static Answer parse(String body) {
        Object v;
        try {
            v = Json.parse(body);
        } catch (RuntimeException e) {
            return new Answer(false, "stop-check answer is not JSON");
        }
        if (!(v instanceof Map<?, ?> m)) return new Answer(false, "stop-check answer is not a JSON object");
        String reason = m.get("reason") instanceof String s ? clip(s) : "";
        return new Answer(Boolean.TRUE.equals(m.get("ready")), reason);
    }

    private static String clip(String s) {
        String one = s.replaceAll("[\\r\\n]+", " ").strip();
        return one.length() > MAX_REASON ? one.substring(0, MAX_REASON) + "…" : one;
    }
}
