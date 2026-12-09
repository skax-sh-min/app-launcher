package com.applauncher.client;

import java.util.Map;

/**
 * 앱이 런처와 이야기하는 데 필요한 값 — DESIGN §5.2 · §9.5. 앱 설정 값이 비어 있으면 런처가 앱을 띄울 때 넘긴 환경변수를 쓴다:
 * {@code LAUNCHER_API_URL} · {@code LAUNCHER_APP_TOKEN} · {@code LAUNCHER_APP_ID} · {@code LAUNCHER_APP_VERSION}.
 *
 * @param enabled    false 면 런처를 부르지 않고 런처의 요청도 받지 않는다
 * @param url        런처 앱용 API 의 기본 주소. 비면 런처로 실행되지 않은 것
 * @param token      앱 토큰 — 런처 호출의 Bearer 이자 런처가 보낸 요청의 {@code X-Launcher-Token}
 * @param appId      런처 설정의 앱 id
 * @param appVersion 런처가 알려 준 실행 중인 버전(정보용, 없을 수 있다)
 */
public record LauncherSettings(boolean enabled, String url, String token, String appId, String appVersion) {

    public static final String ENV_URL = "LAUNCHER_API_URL";
    public static final String ENV_TOKEN = "LAUNCHER_APP_TOKEN";
    public static final String ENV_APP_ID = "LAUNCHER_APP_ID";
    public static final String ENV_VERSION = "LAUNCHER_APP_VERSION";

    public LauncherSettings {
        url = clean(url);
        token = clean(token);
        appId = clean(appId);
        appVersion = clean(appVersion);
    }

    /** 앱 설정 값 위에 프로세스 환경변수를 채운다. */
    public static LauncherSettings resolve(boolean enabled, String url, String token, String appId) {
        return resolve(enabled, url, token, appId, System.getenv());
    }

    /** 테스트용 — 환경변수 대신 주어진 맵. */
    public static LauncherSettings resolve(boolean enabled, String url, String token, String appId, Map<String, String> env) {
        return new LauncherSettings(enabled, or(url, env.get(ENV_URL)), or(token, env.get(ENV_TOKEN)), or(appId, env.get(ENV_APP_ID)),
                env.get(ENV_VERSION));
    }

    /** 런처로 실행된 것 같은가 — 주소가 있다. 주소가 맞는 모양인지는 {@link LauncherClient} 가 본다. */
    public boolean managed() {
        return enabled && !url.isEmpty();
    }

    /** 토큰은 로그·화면에 내보내지 않는다. */
    @Override
    public String toString() {
        return "LauncherSettings[enabled=" + enabled + ", url=" + url + ", token=" + (token.isEmpty() ? "(none)" : "***")
                + ", appId=" + appId + ", appVersion=" + appVersion + "]";
    }

    private static String or(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String clean(String v) {
        return v == null ? "" : v.strip();
    }
}
