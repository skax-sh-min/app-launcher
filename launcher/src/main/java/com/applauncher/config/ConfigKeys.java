package com.applauncher.config;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 앱 설정 키의 목록과 성질 — 런처가 아는 키, 설정 API 로 바꿀 수 없는 키, 바꾼 값이 언제 반영되는지(DESIGN §9.7 "설정 화면").
 */
public final class ConfigKeys {

    private ConfigKeys() {
    }

    /** 런처가 아는 키 — 설정 API 의 키 목록이 이 순서다. {@code env.*} 는 따로. */
    public static final List<String> KNOWN_ORDER = List.of(
            "id", "enabled", "home", "origin", "approved", "on-down", "run.type", "remote.host", "remote.home",
            "java.bin", "java.opts", "args", "jar.name", "jar.path", "env-file", "start.on-launcher-start",
            "depends-on", "depends-on.timeout", "depends-on.on-failure",
            "health.url", "health.ready-delay", "health.startup-timeout", "health.interval", "health.timeout",
            "health.failure-threshold", "health.on-failure",
            "shutdown.url", "shutdown.timeout",
            "restart.delay", "restart.crash-limit", "restart.crash-window", "restart.on-clean-exit",
            "update.source", "update.github.repo", "update.github.asset", "update.github.token-env", "update.github.api-base",
            "update.github.download-hosts", "update.folder.path", "update.folder.asset", "update.check", "update.apply",
            "update.keep-versions", "update.verify.build-info", "update.max-size-mb", "update.signature.public-key",
            "app-api.enabled", "app-api.allow-check", "app-api.allow-apply", "app-api.allow-restart",
            "stop-check.url", "stop-check.interval", "stop-check.timeout",
            "backup.paths", "backup.keep", "backup.dir",
            "hook.pre-update", "hook.post-update", "hook.rollback", "hook.timeout");

    public static final Set<String> KNOWN = Set.copyOf(KNOWN_ORDER);

    /**
     * 설정 API 로 바꿀 수 없는 키 — {@code id}·{@code home} 은 파일 이름·잠금·상태 파일이 따라가야 하고, {@code origin}·{@code run.type}·
     * {@code remote.*} 는 자동 등록이 정한 것이며, {@code approved} 는 승인으로만 바뀐다(DESIGN §9.6).
     */
    public static final Set<String> READ_ONLY = Set.of("id", "home", "origin", "approved", "run.type", "remote.host", "remote.home");

    /** 프로세스를 띄울 때 쓰는 키 — 돌고 있는 프로세스는 옛 값이다(다음 시작부터). 🔒 런처 PC 에서만 고친다(콘솔이 판정한다). */
    public static final Set<String> LAUNCH = Set.of("java.bin", "java.opts", "args", "jar.name", "jar.path", "env-file");

    /** 다음 업데이트 때 쓰는 키. */
    private static final Set<String> NEXT_UPDATE_PREFIXES = new LinkedHashSet<>(List.of("stop-check.", "backup.", "hook."));

    public static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** {@code env.<이름>} 꼴인가 — 이름은 환경변수 이름. */
    public static boolean isEnv(String key) {
        return key.startsWith("env.") && ENV_NAME.matcher(key.substring(4)).matches();
    }

    /** 설정 API 로 값을 넣을 수 있는 키인가. */
    public static boolean settable(String key) {
        return (KNOWN.contains(key) || isEnv(key)) && !READ_ONLY.contains(key);
    }

    /** 바꾼 값이 언제 반영되는가 — {@code now} · {@code next-start} · {@code next-update}. */
    public static String applies(String key) {
        if (LAUNCH.contains(key) || key.startsWith("env.")) return "next-start";
        for (String p : NEXT_UPDATE_PREFIXES) {
            if (key.startsWith(p)) return "next-update";
        }
        return "now";
    }
}
