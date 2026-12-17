package com.applauncher.client;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 자동 등록(DESIGN §9.6)의 설정 — 앱 설정 값이 비면 환경변수, 그것도 없으면 기본값.
 *
 * <pre>
 * enabled        APP_LAUNCHER_REGISTER         true
 * host           APP_LAUNCHER_HOST             127.0.0.1   루프백 · 이 PC 의 IP · 같은 서브넷의 IP 리터럴만
 * port           APP_LAUNCHER_PORT             7070
 * appId          APP_LAUNCHER_APP_ID           (앱 설정 app-launcher.app-id, spring.application.name)
 * healthUrl      APP_LAUNCHER_HEALTH_URL       (스타터의 {base-path}/health)
 * envNames       APP_LAUNCHER_REGISTER_ENV     (없음) — 앱 설정 env.* 로 옮길 환경변수 이름들
 * githubRepo     APP_LAUNCHER_GITHUB_REPO      (없음) — 공개 저장소 owner/name. 있으면 업데이트 설정까지
 * githubAsset    APP_LAUNCHER_GITHUB_ASSET     (실행 중인 jar 이름에서)
 * updateApply    APP_LAUNCHER_UPDATE_APPLY     manual
 * retryInterval  -                             1m          런처를 못 찾았을 때 다시 묻는 첫 간격 — 다시 할 때마다 두 배
 * retryAttempts  -                             5           등록 요청의 최대 횟수(처음 요청 포함). 다 실패하면 그만둔다
 * </pre>
 */
public record RegistrationSettings(boolean enabled, String host, int port, String appId, String healthUrl, List<String> envNames,
                                   String githubRepo, String githubAsset, String updateApply, Duration retryInterval,
                                   int retryAttempts) {

    /** 등록 요청의 기본 최대 횟수 — 1·2·4·8분 간격으로 다섯 번(약 15분). 런처 없이 실행되는 앱이 끝없이 시도하지 않게(DESIGN §9.6). */
    public static final int DEFAULT_RETRY_ATTEMPTS = 5;

    public static final String ENV_ENABLED = "APP_LAUNCHER_REGISTER";
    public static final String ENV_HOST = "APP_LAUNCHER_HOST";
    public static final String ENV_PORT = "APP_LAUNCHER_PORT";
    public static final String ENV_APP_ID = "APP_LAUNCHER_APP_ID";
    public static final String ENV_HEALTH_URL = "APP_LAUNCHER_HEALTH_URL";
    public static final String ENV_NAMES = "APP_LAUNCHER_REGISTER_ENV";
    public static final String ENV_GITHUB_REPO = "APP_LAUNCHER_GITHUB_REPO";
    public static final String ENV_GITHUB_ASSET = "APP_LAUNCHER_GITHUB_ASSET";
    public static final String ENV_UPDATE_APPLY = "APP_LAUNCHER_UPDATE_APPLY";
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 7070;

    public RegistrationSettings {
        host = clean(host);
        appId = clean(appId);
        healthUrl = clean(healthUrl);
        envNames = List.copyOf(envNames);
        githubRepo = clean(githubRepo);
        githubAsset = clean(githubAsset);
        updateApply = clean(updateApply).isEmpty() ? "manual" : clean(updateApply).toLowerCase(Locale.ROOT);
        if (retryInterval == null || retryInterval.isNegative() || retryInterval.isZero()) retryInterval = Duration.ofMinutes(1);
        if (retryAttempts < 1) retryAttempts = DEFAULT_RETRY_ATTEMPTS;
    }

    /** 횟수를 적지 않은 것 — {@link #DEFAULT_RETRY_ATTEMPTS}. */
    public RegistrationSettings(boolean enabled, String host, int port, String appId, String healthUrl, List<String> envNames,
                                String githubRepo, String githubAsset, String updateApply, Duration retryInterval) {
        this(enabled, host, port, appId, healthUrl, envNames, githubRepo, githubAsset, updateApply, retryInterval, DEFAULT_RETRY_ATTEMPTS);
    }

    /**
     * 다시 하기 전에 기다리는 시간들 — 첫 간격부터 두 배씩, {@code retryAttempts - 1} 개. 기본은 1·2·4·8분.
     */
    public List<Duration> retryDelays() {
        List<Duration> out = new ArrayList<>();
        Duration d = retryInterval;
        for (int i = 1; i < retryAttempts; i++) {
            out.add(d);
            d = d.multipliedBy(2);
        }
        return List.copyOf(out);
    }

    /**
     * 앱 설정 값({@code null}·빈 값·0 이면 없음) 위에 환경변수를 채운다.
     *
     * @param enabled 앱 설정 값. null 이면 {@code APP_LAUNCHER_REGISTER}, 그것도 없으면 true
     */
    public static RegistrationSettings resolve(Boolean enabled, String host, int port, String appId, String healthUrl, String envNames,
                                               String githubRepo, String githubAsset, String updateApply, Duration retryInterval,
                                               Map<String, String> env) {
        return resolve(enabled, host, port, appId, healthUrl, envNames, githubRepo, githubAsset, updateApply, retryInterval, 0, env);
    }

    /**
     * @param retryAttempts 앱 설정 값. 0 이하면 {@link #DEFAULT_RETRY_ATTEMPTS}
     */
    public static RegistrationSettings resolve(Boolean enabled, String host, int port, String appId, String healthUrl, String envNames,
                                               String githubRepo, String githubAsset, String updateApply, Duration retryInterval,
                                               int retryAttempts, Map<String, String> env) {
        boolean on = enabled != null ? enabled : !"false".equalsIgnoreCase(clean(env.get(ENV_ENABLED)));
        int p = port > 0 ? port : parsePort(env.get(ENV_PORT));
        return new RegistrationSettings(on, or(or(host, env.get(ENV_HOST)), DEFAULT_HOST), p, or(appId, env.get(ENV_APP_ID)),
                or(healthUrl, env.get(ENV_HEALTH_URL)), names(or(envNames, env.get(ENV_NAMES))), or(githubRepo, env.get(ENV_GITHUB_REPO)),
                or(githubAsset, env.get(ENV_GITHUB_ASSET)), or(updateApply, env.get(ENV_UPDATE_APPLY)),
                retryInterval, retryAttempts);
    }

    /** 환경변수만으로 — Spring 이 없는 앱. */
    public static RegistrationSettings fromEnvironment(String appId) {
        return resolve(null, null, 0, appId, null, null, null, null, null, null, System.getenv());
    }

    /**
     * 앱 이름({@code spring.application.name})을 앱 id 규칙({@code [a-z0-9][a-z0-9-]{0,39}})에 맞춘다 — 소문자로, 그 밖의 글자는 {@code -} 로,
     * 앞의 {@code -} 는 떼고 40자까지. 맞출 수 없으면 빈 값.
     */
    public static String normalizeId(String name) {
        if (name == null) return "";
        String s = name.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-").replaceAll("^-+", "");
        if (s.length() > 40) s = s.substring(0, 40);
        return s.matches("[a-z0-9][a-z0-9-]{0,39}") ? s : "";
    }

    /** 앱 설정의 app id 가 비었을 때 쓸 값으로 바꾼 사본. */
    public RegistrationSettings withAppIdIfEmpty(String id) {
        return appId.isEmpty() ? new RegistrationSettings(enabled, host, port, id, healthUrl, envNames, githubRepo, githubAsset,
                updateApply, retryInterval, retryAttempts) : this;
    }

    private static int parsePort(String v) {
        try {
            int p = Integer.parseInt(clean(v));
            return p > 0 && p <= 65535 ? p : DEFAULT_PORT;
        } catch (NumberFormatException e) {
            return DEFAULT_PORT;
        }
    }

    private static List<String> names(String v) {
        List<String> out = new ArrayList<>();
        for (String s : clean(v).split(",")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }

    private static String or(String value, String fallback) {
        return value == null || value.isBlank() ? clean(fallback) : value.strip();
    }

    private static String clean(String v) {
        return v == null ? "" : v.strip();
    }
}
