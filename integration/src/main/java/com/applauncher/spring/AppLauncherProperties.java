package com.applauncher.spring;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.Ordered;

/**
 * {@code app-launcher.*} — DESIGN §9.5. 주소·토큰·앱 id 가 비면 런처가 넘긴 환경변수({@code LAUNCHER_API_URL} · {@code LAUNCHER_APP_TOKEN} ·
 * {@code LAUNCHER_APP_ID})를 쓴다 — 보통은 아무것도 적지 않는다.
 */
@ConfigurationProperties(prefix = "app-launcher")
public class AppLauncherProperties {

    /** false 면 아무것도 등록하지 않는다. */
    private boolean enabled = true;
    /** 런처 앱용 API 주소. 비면 {@code LAUNCHER_API_URL}. */
    private String url = "";
    /** 앱 토큰. 비면 {@code LAUNCHER_APP_TOKEN}. */
    private String token = "";
    /** 런처 설정의 앱 id. 비면 {@code LAUNCHER_APP_ID}, 그것도 없으면 {@code spring.application.name}. */
    private String appId = "";
    /** 정지 확인·정상 종료 엔드포인트의 앞 경로 — {@code {base-path}/stop-check}, {@code {base-path}/shutdown}. */
    private String basePath = "/internal/launcher";
    /** false 면 엔드포인트와 그 보안 체인만 끈다(클라이언트는 남는다). */
    private boolean endpointsEnabled = true;
    /** 엔드포인트 전용 보안 체인의 순서 — 앱의 체인보다 먼저 잡혀야 한다. */
    private int securityOrder = Ordered.HIGHEST_PRECEDENCE + 100;
    /** 종료 요청에 202 를 돌려준 뒤 실제로 종료를 시작하기까지 — 응답이 먼저 나가게. */
    private long shutdownDelayMillis = 300;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getBasePath() {
        return basePath;
    }

    public void setBasePath(String basePath) {
        this.basePath = basePath;
    }

    public boolean isEndpointsEnabled() {
        return endpointsEnabled;
    }

    public void setEndpointsEnabled(boolean endpointsEnabled) {
        this.endpointsEnabled = endpointsEnabled;
    }

    public int getSecurityOrder() {
        return securityOrder;
    }

    public void setSecurityOrder(int securityOrder) {
        this.securityOrder = securityOrder;
    }

    public long getShutdownDelayMillis() {
        return shutdownDelayMillis;
    }

    public void setShutdownDelayMillis(long shutdownDelayMillis) {
        this.shutdownDelayMillis = shutdownDelayMillis;
    }

    /** {@code base-path} 를 {@code /x/y} 모양으로 — 앞 {@code /} 하나, 뒤 {@code /} 없음. */
    public String normalizedBasePath() {
        String p = basePath == null || basePath.isBlank() ? "/internal/launcher" : basePath.strip();
        if (!p.startsWith("/")) p = "/" + p;
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }
}
