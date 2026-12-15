package com.applauncher.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * HTTP 호출의 전체 시간 제한. {@link HttpRequest.Builder#timeout} 은 응답 <b>헤더</b>까지만 막는다 — 헤더를 보낸 뒤 본문을 멈춘 상대는 부른
 * 스레드를 끝없이 붙잡는다(JDK 21 에서 재현: 1초 제한이 상대가 연결을 끊을 때까지 기다렸다). 앱의 health·정지 확인·종료 응답이 그러면
 * 감독 루프나 업데이트 작업이 멈추므로, 헤더와 본문을 다 받기까지를 {@code total} 로 묶는다.
 */
public final class HttpCalls {

    private HttpCalls() {
    }

    /**
     * 보내고 응답 전체(헤더 + 본문)를 {@code total} 안에 받는다. 넘기면 요청을 취소하고 {@link HttpTimeoutException}.
     *
     * @throws IOException 연결 실패·시간 초과 등
     */
    public static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                           Duration total) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<T>> f = client.sendAsync(request, handler);
        try {
            return f.get(Math.max(1, total.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new HttpTimeoutException("no complete response within " + Durations.format(total));
        } catch (InterruptedException e) {
            f.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException r) throw r;
            throw new IOException(cause);
        }
    }

    /**
     * 본문을 앞에서 {@code max} 바이트까지만 받는다 — 그 뒤는 읽지 않고 연결을 끊는다. 상한을 넘었는지 알려면 {@code max + 1} 로 받아 길이를 본다.
     */
    public static HttpResponse.BodyHandler<byte[]> upTo(int max) {
        return info -> new UpTo(max);
    }

    private static final class UpTo implements HttpResponse.BodySubscriber<byte[]> {
        private final int max;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        UpTo(int max) {
            this.max = Math.max(0, max);
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            if (max == 0) {
                body.complete(new byte[0]);
                s.cancel();
                return;
            }
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (body.isDone()) return;
            for (ByteBuffer b : items) {
                int n = Math.min(b.remaining(), max - out.size());
                byte[] chunk = new byte[n];
                b.get(chunk);
                out.write(chunk, 0, n);
                if (out.size() >= max) {
                    body.complete(out.toByteArray());
                    subscription.cancel();
                    return;
                }
            }
        }

        @Override
        public void onError(Throwable t) {
            body.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            body.complete(out.toByteArray());
        }
    }
}
