package com.applauncher.config;

import java.time.Duration;

/**
 * 자동 등록 앱({@code origin=registered})의 감시 주기 — {@code launcher.properties} 의 {@code monitor.*}(DESIGN §4.1, §9.6). 앱 설정에
 * {@code health.interval} · {@code health.failure-threshold} · {@code update.check} 를 적으면 그 값이 이긴다. 사람이 쓴 앱과는 관계없다.
 *
 * @param updateCheck {@code update.check} 와 같은 형식({@code interval:1h} 등)
 */
public record MonitorDefaults(Duration interval, int failureThreshold, String updateCheck) {

    public static final MonitorDefaults DEFAULT = new MonitorDefaults(Duration.ofMinutes(10), 3, "interval:1h");
}
