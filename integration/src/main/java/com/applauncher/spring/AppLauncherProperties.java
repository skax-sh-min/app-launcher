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
    /** 자동 등록 — 런처 밖에서 실행됐을 때 같은 PC(또는 서브넷)의 런처에 스스로 등록한다(DESIGN §9.6). */
    private final Register register = new Register();
    /** 생명주기 알림 — 앱이 스스로 끝날 때 런처에 종료를 미리 알린다(DESIGN §9.8). */
    private final Lifecycle lifecycle = new Lifecycle();

    public Register getRegister() {
        return register;
    }

    public Lifecycle getLifecycle() {
        return lifecycle;
    }

    /** {@code app-launcher.lifecycle.*} — 비면 환경변수 {@code APP_LAUNCHER_LIFECYCLE}, 그것도 없으면 켜짐. */
    public static class Lifecycle {
        /** 종료 예고·생존 알림을 보낼지. 비면 APP_LAUNCHER_LIFECYCLE, 그것도 없으면 true. */
        private Boolean enabled;
        /** 생존 알림 간격(±20%) — 0 이면 보내지 않는다. */
        private java.time.Duration aliveInterval = com.applauncher.client.LauncherLifecycle.DEFAULT_ALIVE_INTERVAL;

        public java.time.Duration getAliveInterval() {
            return aliveInterval;
        }

        public void setAliveInterval(java.time.Duration aliveInterval) {
            this.aliveInterval = aliveInterval;
        }

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * {@code app-launcher.register.*} — 비면 환경변수({@code APP_LAUNCHER_REGISTER} · {@code APP_LAUNCHER_HOST} · {@code APP_LAUNCHER_PORT} ·
     * {@code APP_LAUNCHER_APP_ID} · {@code APP_LAUNCHER_HEALTH_URL} · {@code APP_LAUNCHER_REGISTER_ENV} · {@code APP_LAUNCHER_GITHUB_REPO} ·
     * {@code APP_LAUNCHER_GITHUB_ASSET} · {@code APP_LAUNCHER_UPDATE_APPLY}), 그것도 없으면 기본값.
     */
    public static class Register {
        /** 비면 APP_LAUNCHER_REGISTER, 그것도 없으면 true. */
        private Boolean enabled;
        /** 런처 주소(IP). 비면 APP_LAUNCHER_HOST, 그것도 없으면 127.0.0.1. */
        private String host = "";
        /** 런처 API 포트. 0 이면 APP_LAUNCHER_PORT, 그것도 없으면 7070. */
        private int port;
        /** 런처가 쓸 상태 확인 URL. 비면 APP_LAUNCHER_HEALTH_URL, 그것도 없으면 이 스타터의 {base-path}/health. */
        private String healthUrl = "";
        /** 런처 설정 env.* 로 옮길 환경변수 이름(쉼표). 비면 APP_LAUNCHER_REGISTER_ENV. */
        private String env = "";
        /** 공개 GitHub 저장소 owner/name — 있으면 첫 등록 때 업데이트 설정까지. 비면 APP_LAUNCHER_GITHUB_REPO. */
        private String githubRepo = "";
        /** 릴리즈 첨부 파일 이름 패턴. 비면 APP_LAUNCHER_GITHUB_ASSET, 그것도 없으면 실행 중인 jar 이름에서. */
        private String githubAsset = "";
        /** manual | auto. 비면 APP_LAUNCHER_UPDATE_APPLY, 그것도 없으면 manual. */
        private String updateApply = "";
        /** 런처를 못 찾았을 때 다시 묻는 첫 간격 — 다시 할 때마다 두 배. */
        private java.time.Duration retryInterval = java.time.Duration.ofMinutes(1);
        /** 등록 요청의 최대 횟수(처음 요청 포함). 다 실패하면 그만둔다 — 기본 5(1·2·4·8분 간격, 약 15분). */
        private int retryAttempts = com.applauncher.client.RegistrationSettings.DEFAULT_RETRY_ATTEMPTS;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public String getHealthUrl() {
            return healthUrl;
        }

        public void setHealthUrl(String healthUrl) {
            this.healthUrl = healthUrl;
        }

        public String getEnv() {
            return env;
        }

        public void setEnv(String env) {
            this.env = env;
        }

        public String getGithubRepo() {
            return githubRepo;
        }

        public void setGithubRepo(String githubRepo) {
            this.githubRepo = githubRepo;
        }

        public String getGithubAsset() {
            return githubAsset;
        }

        public void setGithubAsset(String githubAsset) {
            this.githubAsset = githubAsset;
        }

        public String getUpdateApply() {
            return updateApply;
        }

        public void setUpdateApply(String updateApply) {
            this.updateApply = updateApply;
        }

        public java.time.Duration getRetryInterval() {
            return retryInterval;
        }

        public void setRetryInterval(java.time.Duration retryInterval) {
            this.retryInterval = retryInterval;
        }

        public int getRetryAttempts() {
            return retryAttempts;
        }

        public void setRetryAttempts(int retryAttempts) {
            this.retryAttempts = retryAttempts;
        }
    }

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
