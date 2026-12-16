package com.applauncher.config;

import java.net.URI;
import java.nio.file.Path;
import java.security.PublicKey;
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
        StopCheck stopCheck,
        Backup backup,
        Hooks hooks,
        Registration registration) {

    /** 승인만 바꾼 사본 — {@code --ctl approve}(DESIGN §9.6). */
    public AppConfig withApproved(boolean approved) {
        Registration r = registration;
        return new AppConfig(id, enabled, home, run, health, shutdown, restart, deps, update, appApi, stopCheck, backup, hooks,
                new Registration(r.origin(), approved, r.onDown(), r.remoteHost(), r.remoteHome()));
    }

    /** 다른 PC 의 자동 등록 앱인가({@code run.type=remote}) — 런처가 띄우지 않고 감시·정상 종료 요청만 한다(DESIGN §9.6). */
    public boolean remote() {
        return registration.remote();
    }

    /** 런처가 이 앱의 프로세스를 새로 띄워도 되는가 — 원격 앱은 띄울 수 없고, {@code approved=false} 면 승인 전이다. */
    public boolean launchable() {
        return !remote() && registration.approved();
    }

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

    /**
     * @param githubDownloadHosts 내려받기가 리다이렉트되어 갈 수 있는 호스트 — 정확한 이름 또는 {@code *.example.com}(그 아래 이름 전부).
     *                            API 호스트는 늘 허용한다
     * @param signatureKey        릴리즈 서명을 확인할 공개키({@code update.signature.public-key}). null 이면 서명을 요구하지 않는다
     */
    public record Update(UpdateSource source, String githubRepo, String githubAsset, String githubTokenEnv,
                         URI githubApiBase, List<String> githubDownloadHosts, Path folder, String folderAsset, Schedule check,
                         boolean autoApply, int keepVersions, boolean verifyBuildInfo, long maxBytes, PublicKey signatureKey) {
    }

    /**
     * 앱용 API(DESIGN §9.3) 사용 여부 — 업데이트를 쓰는 앱이거나 {@code app-api.allow-restart} 가 켜진 앱만 앱 토큰으로 런처를 부를 수 있다.
     */
    public boolean appApiOn() {
        return appApi.enabled() && (updatable() || appApi.allowRestart());
    }

    /** {@code allowRestart} — 앱이 자기 재시작을 요청할 수 있다(설정 변경 적용 등). 업데이트 사용 여부와 관계없다. */
    public record AppApi(boolean enabled, boolean allowCheck, boolean allowApply, boolean allowRestart) {
    }

    /** 정지 전에 앱에 "지금 멈춰도 되는가" 를 묻는다 — DESIGN §7.3. {@code timeout} 이 0 이면 무제한. {@code url} 이 null 이면 묻지 않는다. */
    public record StopCheck(URI url, Duration interval, Duration timeout) {
        public boolean unlimited() {
            return timeout.isZero();
        }
    }

    /** 업데이트 때 백업·롤백 때 복원할 경로 — DESIGN §7.4. {@code paths} 가 비면 데이터 백업은 없다. */
    public record Backup(List<Path> paths, int keep, Path dir) {
        public boolean enabled() {
            return !paths.isEmpty();
        }
    }

    public record Hooks(HookSpec preUpdate, HookSpec postUpdate, HookSpec rollback, Duration timeout) {
    }

    /** {@code origin} — 사람이 쓴 설정인가, 자동 등록이 만든 설정인가(DESIGN §9.6). */
    public enum Origin { CONFIG, REGISTERED }

    /** {@code on-down} — 앱이 죽었을 때(예상하지 않은 종료, 연속 실패): 다시 띄운다 | 감시를 멈추고(OFFLINE) 앱의 다시 알림을 기다린다. */
    public enum OnDown { RESTART, PAUSE }

    /**
     * 자동 등록 관련 값 — DESIGN §4.2, §9.6.
     *
     * @param approved   false 면 런처가 이 앱의 프로세스를 새로 띄우지 않는다(감시·종료는 한다)
     * @param remoteHost {@code run.type=remote} 일 때 그 앱의 PC 주소(IP 리터럴), 아니면 null
     * @param remoteHome 원격 앱의 그 PC 의 작업 폴더 — 보이기와 다시 알림 대조용. 없으면 빈 값
     */
    public record Registration(Origin origin, boolean approved, OnDown onDown, String remoteHost, String remoteHome) {
        public boolean remote() {
            return remoteHost != null;
        }

        public boolean registered() {
            return origin == Origin.REGISTERED;
        }
    }
}
