package com.applauncher.spring;

import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;

/**
 * 기본 종료 — 잠시 뒤 {@code SpringApplication.exit} 로 컨텍스트를 정상 종료하고(빈 소멸·진행 중 작업 마무리) 그 종료 코드로 JVM 을 끝낸다.
 * 응답을 먼저 보내야 런처가 "요청을 받았다" 를 안다 — 그 자리에서 끝내면 응답 전에 연결이 끊겨 런처가 강제 종료로 넘어간다.
 */
public class SpringLauncherShutdown implements LauncherShutdown {

    private static final Logger LOG = Logger.getLogger(SpringLauncherShutdown.class.getName());

    private final ApplicationContext context;
    private final long delayMillis;
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();

    public SpringLauncherShutdown(ApplicationContext context, long delayMillis) {
        this.context = context;
        this.delayMillis = Math.max(0, delayMillis);
    }

    @Override
    public void exitLater(String reason) {
        if (!started.compareAndSet(false, true)) return;   // 이미 종료 중 — 종료 스레드는 하나만
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            LOG.log(Level.WARNING, "[app-launcher] shutting down: {0}", reason);
            int code = SpringApplication.exit(context, () -> 0);
            System.exit(code);
        }, "app-launcher-shutdown");
        t.setDaemon(false);
        t.start();
    }
}
