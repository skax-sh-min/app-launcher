package com.applauncher.spring;

/** 런처의 종료 요청을 실행하는 방법 — 기본은 {@link SpringLauncherShutdown}. 앱이 바꾸려면 이 타입의 빈을 둔다. */
@FunctionalInterface
public interface LauncherShutdown {

    /** 곧(응답이 나간 뒤) 정상 종료를 시작한다. 돌아올 때는 아직 종료 전이다. */
    void exitLater(String reason);
}
