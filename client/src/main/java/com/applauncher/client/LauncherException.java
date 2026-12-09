package com.applauncher.client;

/** 런처가 요청을 거절했다 — 런처의 HTTP 상태와 런처가 준 사유. 연결하지 못하면 503, 런처로 실행되지 않았으면 409. */
public final class LauncherException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final int status;

    public LauncherException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
