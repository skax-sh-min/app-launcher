package com.applauncher.console.launcher;

/**
 * 런처가 거절했다({@code {"code","message"}}) 또는 런처에 닿지 못했다({@link #unreachable()}). 화면은 {@code code} 를 한국어 문장으로 바꾼다.
 */
public class LauncherException extends RuntimeException {

    /** 런처에 닿지 못했을 때의 상태 값. */
    public static final int UNREACHABLE = 0;

    private final int status;
    private final String code;

    public LauncherException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code == null ? "unknown" : code;
    }

    public static LauncherException unreachable(String why) {
        return new LauncherException(UNREACHABLE, "unreachable", why);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public boolean unreachable() {
        return status == UNREACHABLE;
    }
}
