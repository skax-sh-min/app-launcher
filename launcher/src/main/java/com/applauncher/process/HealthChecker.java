package com.applauncher.process;

import com.applauncher.util.HttpCalls;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

/** liveness 확인 — {@code GET url} 이 200 이면 정상. DESIGN §6. */
public final class HealthChecker {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private HealthChecker() {
    }

    public record Result(boolean ok, int status, long millis, String error, Instant at) {
    }

    /** @param timeout 응답 전체(헤더 + 본문)의 제한 — {@code health.timeout} */
    public static Result check(URI url, Duration timeout) {
        long t0 = System.nanoTime();
        Instant at = Instant.now();
        try {
            HttpRequest req = HttpRequest.newBuilder(url).timeout(timeout).GET().header("User-Agent", "app-launcher").build();
            int status = HttpCalls.send(HTTP, req, HttpResponse.BodyHandlers.discarding(), timeout).statusCode();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new Result(status == 200, status, ms, status == 200 ? null : "status " + status, at);
        } catch (IOException e) {
            return new Result(false, 0, (System.nanoTime() - t0) / 1_000_000, e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()), at);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, 0, 0, "interrupted", at);
        } catch (IllegalArgumentException e) {
            return new Result(false, 0, 0, "bad url", at);
        } catch (RuntimeException e) {
            return new Result(false, 0, (System.nanoTime() - t0) / 1_000_000, e.toString(), at);
        }
    }
}
