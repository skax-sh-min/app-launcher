package com.applauncher.spring;

import org.springframework.context.ApplicationEvent;

/** 런처가 정상 종료를 요청했다 — 종료를 시작하기 직전에 발행한다. 앱이 감사 기록 등에 쓴다. */
public class LauncherShutdownRequestedEvent extends ApplicationEvent {

    private static final long serialVersionUID = 1L;
    private final String remoteAddress;

    public LauncherShutdownRequestedEvent(Object source, String remoteAddress) {
        super(source);
        this.remoteAddress = remoteAddress;
    }

    public String remoteAddress() {
        return remoteAddress;
    }
}
