package com.applauncher.spring;

import com.applauncher.client.LauncherLifecycle;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.SmartApplicationListener;

/**
 * 앱이 스스로 끝날 때 런처에 종료를 미리 알린다(DESIGN §9.8.1) — 이 컨텍스트가 닫히기 시작할 때({@link ContextClosedEvent}: 웹 서버의 정상
 * 종료보다 앞). 준비({@link ApplicationReadyEvent}) 전의 종료(기동 실패)와 런처가 요청한 종료({@link LauncherShutdownRequestedEvent})는 알리지
 * 않는다. 보내기는 {@link LauncherLifecycle} — 최대 2초, 다시 하지 않는다.
 */
public class LauncherLifecycleNotifier implements SmartApplicationListener, ApplicationContextAware {

    private final LauncherLifecycle lifecycle;
    private ApplicationContext context;

    public LauncherLifecycleNotifier(LauncherLifecycle lifecycle) {
        this.lifecycle = lifecycle;
    }

    @Override
    public void setApplicationContext(ApplicationContext context) {
        this.context = context;
    }

    @Override
    public boolean supportsEventType(Class<? extends ApplicationEvent> type) {
        return ApplicationReadyEvent.class.isAssignableFrom(type) || ContextClosedEvent.class.isAssignableFrom(type)
                || LauncherShutdownRequestedEvent.class.isAssignableFrom(type);
    }

    @Override
    public void onApplicationEvent(ApplicationEvent event) {
        if (event instanceof LauncherShutdownRequestedEvent) {
            lifecycle.launcherRequestedShutdown();
        } else if (event instanceof ApplicationReadyEvent ready) {
            if (ready.getApplicationContext() == context) lifecycle.markReady();
        } else if (event instanceof ContextClosedEvent closed) {
            // 자식 컨텍스트(관리 포트 등)가 닫히는 것은 앱의 종료가 아니다
            if (closed.getApplicationContext() == context) lifecycle.announceStopping("context-closed");
        }
    }

    @Override
    public int getOrder() {
        return LOWEST_PRECEDENCE;
    }
}
