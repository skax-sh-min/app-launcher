package com.applauncher.supervisor;

import java.util.Locale;

/** 앱 하나의 상태 — DESIGN §5.1. */
public enum AppState {
    STOPPED, WAITING, STARTING, RUNNING, UNHEALTHY, RESTARTING, FAILED, UPDATING,
    /** {@code on-down=pause} 인 앱이 죽었거나 답하지 않아 감시를 멈췄다 — 앱의 다시 알림이나 start 를 기다린다(DESIGN §9.6). */
    OFFLINE,
    CONFIG_ERROR;

    public String lower() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** 프로세스가 있어야 하는(또는 곧 생길) 상태 — 중지·cascade 판정에 쓴다. */
    public boolean active() {
        return this == WAITING || this == STARTING || this == RUNNING || this == UNHEALTHY || this == RESTARTING || this == UPDATING;
    }
}
