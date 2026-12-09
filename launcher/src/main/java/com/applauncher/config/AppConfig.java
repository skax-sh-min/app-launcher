package com.applauncher.config;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 앱 하나의 설정 — {@code apps/<id>.properties} 를 {@link AppConfigParser} 가 검증해 만든다. 불변. DESIGN §4.2. */
public record AppConfig(
        String id,
        boolean enabled,
        Path home,
        Run run,
        Health health,
        Shutdown shutdown,
        Restart restart,
        Deps deps,
        Update update,
        AppApi appApi,
        Hooks hooks) {

    /** 업데이트를 쓰는 앱인가 (DESIGN §4.4 — none 이면 실행·중지만). */
    public boolean updatable() {
        return update.source() != UpdateSource.NONE;
    }

    /** 고정 jar 경로로 실행하는가. 아니면 {@code versions/} + {@code current.txt}. */
    public boolean fixedJar() {
        return run.jarPath() != null;
    }

    public record Run(Path javaBin, List<String> javaOpts, List<String> args, String jarName, Path jarPath,
                      Map<String, String> env, Path envFile, boolean startOnLauncherStart) {
        /** {@code jar.name} 의 {@code {version}} 을 채운다. */
        public String jarFileName(String version) {
            return jarName.replace("{version}", version);
        }
    }

    public enum OnHealthFailure { RESTART, REPORT }

    public record Health(URI url, Duration readyDelay, Duration startupTimeout, Duration interval, Duration timeout,
                         int failureThreshold, OnHealthFailure onFailure) {
    }

    public record Shutdown(URI url, Duration timeout) {
    }

    public record Restart(Duration delay, int crashLimit, Duration crashWindow, boolean onCleanExit) {
    }

    public enum OnDependencyFailure { IGNORE, STOP, RESTART }

    public record Deps(List<String> dependsOn, Duration timeout, OnDependencyFailure onFailure) {
    }

    public enum UpdateSource { NONE, GITHUB, FOLDER }

    /** 확인 주기 — manual(사람이 부를 때만) · interval · cron. */
    public record Schedule(String kind, Duration interval, String cron) {
        public static final Schedule MANUAL = new Schedule("manual", null, null);
    }

    public record Update(UpdateSource source, String githubRepo, String githubAsset, String githubTokenEnv,
                         URI githubApiBase, Path folder, String folderAsset, Schedule check, boolean autoApply,
                         int keepVersions, boolean verifyBuildInfo, long maxBytes) {
    }

    public record AppApi(boolean enabled, boolean allowCheck, boolean allowApply) {
    }

    public record Hooks(HookSpec preUpdate, HookSpec postUpdate, HookSpec rollback, Duration timeout) {
    }
}
