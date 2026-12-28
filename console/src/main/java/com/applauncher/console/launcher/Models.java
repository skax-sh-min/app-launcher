package com.applauncher.console.launcher;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/** 관리 API 응답 — 필요한 필드만. 모르는 필드는 무시한다(런처가 필드를 더해도 깨지지 않게, §9.5 호환 규칙). */
public final class Models {

    private Models() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LauncherInfo(String version, String startedAt, Map<String, String> configErrors, String home, Api api,
                               Register register, Monitor monitor, String timeZone, List<String> features) {
        public boolean has(String feature) {
            return features != null && features.contains(feature);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Api(String bind, Integer port) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Register(Boolean enabled, Boolean remote) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Monitor(String interval, Integer failureThreshold, String updateCheck) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Health(String url, String lastAt, Boolean lastOk, Long lastMillis, String lastError, Integer consecutiveFailures) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AppList(List<AppSummary> apps) {
    }

    /** {@code GET /apps} 의 한 줄. 설정 오류 앱은 {@code id}·{@code state}·{@code reason} 만 있다. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AppSummary(String id, String state, String reason, String since, Long pid, String version, Boolean enabled,
                             String origin, Boolean approved, String remoteHost, Health health, List<String> dependsOn,
                             List<String> waitingFor, String updateSource, Boolean updateAvailable, String latestVersion,
                             Boolean updating, LifecycleOperation lifecycleOperation, Boolean restartNeeded, List<String> requiredBy) {
    }

    /** {@code GET /apps/{id}}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AppDetail(String id, String state, String reason, String since, Long pid, String version, Boolean enabled,
                            String origin, Boolean approved, String remoteHost, Health health, List<String> dependsOn,
                            List<String> waitingFor, String updateSource, Boolean updateAvailable, String latestVersion,
                            Boolean updating, LifecycleOperation lifecycleOperation, List<String> restartNeeded, List<String> requiredBy, String home,
                            Integer crashesInWindow, String restartAt, String logFile, UpdateInfo update) {
    }

    /** {@code GET /apps/{id}/update} — {@code canCheck}·{@code canApply} 는 앱 토큰 기준이라 콘솔은 쓰지 않는다. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateInfo(String source, String current, String latest, Boolean available, String notes, String checkedAt,
                             String checkError, Job job, Map<String, String> lastResult) {
        public boolean none() {
            return source == null || source.equals("none");
        }
    }

    /** 진행 중인 업데이트(§7.9) — {@code waiting-stop} 일 때만 기다림 필드가 있다. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Job(String version, String stage, String waitingSince, String waitReason, String waitDeadline) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LifecycleOperation(String operation, String stage, String waitingSince, String waitReason, String waitDeadline) {
    }

    /** {@code GET /apps/{id}/approve} 의 {@code app} — 무엇을 승인하는지(§9.6). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Approval(String id, Boolean approved, String home, String jar, Long jarBytes, String jarSha256, String jarOwner,
                           String javaBin, List<String> javaOpts, List<String> args, List<String> warnings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ApprovalReply(Approval app) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LogView(String file, List<String> lines) {
    }

    /** {@code GET /apps/{id}/config}(§9.7). {@code applied} 는 설정 오류 앱이면 null. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConfigView(String appId, String file, String etag, String text, String state, Boolean applied, List<Problem> errors,
                             List<String> warnings, List<KeyView> keys, List<String> restartNeeded) {
        /** 파일에 적힌 값 — 없으면 null. */
        public String fileValue(String key) {
            if (keys == null) return null;
            for (KeyView k : keys) {
                if (k.key().equals(key)) return k.value();
            }
            return null;
        }

        public KeyView key(String key) {
            if (keys == null) return null;
            for (KeyView k : keys) {
                if (k.key().equals(key)) return k;
            }
            return null;
        }
    }

    /**
     * 키 하나 — {@code value} 는 파일의 값(없으면 null), {@code effective} 는 쓰는 값, {@code from} 은 {@code file}·{@code default}·{@code monitor},
     * {@code applies} 는 {@code now}·{@code next-start}·{@code next-update}.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KeyView(String key, String value, String effective, String from, String applies, Boolean readOnly, Boolean unknown) {
    }

    /** 검증 오류 — {@code key} 는 알 수 있을 때만. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Problem(String key, String message) {
    }
}
