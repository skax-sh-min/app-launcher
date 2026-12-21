package com.applauncher.client;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 시험용 가짜 런처 — {@code POST /apps/demo/lifecycle} 에 온 요청을 "인증 헤더 | 본문" 으로 모은다. 답(상태 · 지연)을 바꿀 수 있다. */
public final class LifecycleTestLauncher implements AutoCloseable {

    private final HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    public final AtomicInteger status = new AtomicInteger(202);
    public final AtomicLong delayMillis = new AtomicLong();

    public LifecycleTestLauncher() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/apps/demo/lifecycle", ex -> {
            requests.add(ex.getRequestHeaders().getFirst("Authorization") + " | "
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMillis.get());
            } catch (InterruptedException ignored) {
                // 답한다
            }
            byte[] b = (status.get() == 202 ? "{\"code\":\"accepted\",\"message\":\"noted\"}" : "{\"code\":\"x\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status.get(), b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<String> requests() {
        return requests;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
