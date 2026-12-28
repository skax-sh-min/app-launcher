package com.applauncher.supervisor;

import com.applauncher.app.AppLayout;
import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfig.OnDependencyFailure;
import com.applauncher.config.AppConfig.OnDown;
import com.applauncher.config.AppConfig.OnHealthFailure;
import com.applauncher.process.AppProcess;
import com.applauncher.process.HealthChecker;
import com.applauncher.process.ProcessControl;
import com.applauncher.process.StopChecker;
import com.applauncher.update.DataBackup;
import com.applauncher.update.HookRunner;
import com.applauncher.update.Release;
import com.applauncher.update.UpdateSource;
import com.applauncher.update.Verifier;
import com.applauncher.util.ConfFile;
import com.applauncher.util.Cron;
import com.applauncher.util.Durations;
import com.applauncher.util.Log;
import com.applauncher.util.Version;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 앱 하나의 감독자 — 상태기계(DESIGN §5.1), 크래시 재시작, liveness(§6), 선후 관계 반응(§5.6), 업데이트 절차(§7), 다시 붙기(§5.4).
 *
 * <p><b>스레드 규칙</b>: 상태를 바꾸는 일은 전부 이 앱의 루프 스레드 하나에서 한다. 바깥은 {@link #submit}/{@link #call} 로 일을 넣고,
 * 읽기는 volatile 필드의 스냅샷({@link #status()})으로 한다. 업데이트의 받기·검증·정지 확인 대기·pre-update hook·백업 공간 확인만 별도
 * 가상 스레드에서 돌고, 결과는 다시 루프로 넣는다 — 그동안에도 health 확인이 계속 돈다. 정지 뒤의 백업·설치·시험·롤백은 루프에서 한다.
 */
public final class Supervisor {

    private static final Pattern VERSION_IN_NAME = Pattern.compile("[0-9A-Za-z.-]+");
    private static final DateTimeFormatter JOB_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Duration WAIT_SLICE = Duration.ofMillis(200);

    /** 승인({@link #approve})과 설정 API({@link #reconfigure})가 바꾼다 — 루프에서만. */
    volatile AppConfig cfg;
    /** {@code jar.name}·{@code jar.path} 가 바뀌면 새로 만든다({@code home} 은 바뀌지 않는다). */
    volatile AppLayout layout;
    private final Peers peers;
    private final Duration tick;
    private final ZoneId zone;
    /** 앱 토큰 — 다음 기동에 {@code LAUNCHER_APP_TOKEN} 으로 넘긴다. {@link #rotateAppToken} 이 바꾼다. */
    private volatile String appToken;
    /**
     * 지금 돌고 있는 프로세스가 받은 토큰 — 정지 확인·정상 종료 요청의 {@code X-Launcher-Token}. 토큰을 바꿔도 앱은 다시 뜰 때까지 옛 값을
     * 쥐고 있으므로, 그 사이의 요청은 이 값으로 해야 앱이 거절하지 않는다(DESIGN §9.3).
     */
    private volatile String runningToken;
    private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    private final Deque<Instant> crashes = new ArrayDeque<>();
    private final Set<String> bouncedDeps = new HashSet<>();
    private Thread loopThread;

    // ── 루프 스레드만 쓰는 값 (읽기는 스냅샷) ──
    private volatile AppState state = AppState.STOPPED;
    private volatile String reason = "";
    private volatile Instant phaseSince = Instant.now();
    private volatile AppProcess proc;
    private volatile Instant startedAt;
    private volatile HealthChecker.Result lastHealth;
    private volatile int consecutiveFailures;
    private volatile Instant restartAt;
    private volatile List<String> waitingFor = List.of();
    private volatile boolean dependencyHold;
    private volatile boolean desiredStopped;
    private volatile String lockProblem;
    private Instant nextHealthAt = Instant.EPOCH;
    /** health 를 묻는 중인 대상(프로세스, 원격 앱이면 감시 회차) — 결과가 돌아오기 전에 또 묻지 않게. */
    private Object healthFor;
    /**
     * 원격 앱(run.type=remote)의 감시 회차 — 프로세스를 볼 수 없으므로 등록·다시 알림·감시 재개마다 새로 만들어, 그전 회차의 health 결과를
     * 버린다. 감시하지 않을 때(OFFLINE · STOPPED)는 null.
     */
    private volatile Object remoteSession;
    /** 원격 앱이 등록·다시 알림 때 알려 준 버전 — 그 PC 의 jar 를 읽을 수 없다. 모르면 빈 값. */
    private volatile String reportedVersion = "";
    private Instant nextCheckAt;
    /**
     * 앱의 종료 예고(DESIGN §9.8.1) — 예고한 대상(프로세스, 원격 앱이면 감시 회차)이 지금 대상과 같을 때만 유효하다. 대상이 바뀌거나
     * {@code shutdown.timeout} 이 지나면 버린다. 루프에서만.
     */
    private StopNotice stopNotice;
    /** 마지막으로 받은 생명주기 알림 — 보이기용. 없으면 null. */
    private volatile Map<String, Object> lastLifecycle;
    /** 마지막으로 받은 생존 알림의 시각 — 보이기용. 없으면 null. */
    private volatile Instant lastAliveAt;
    /** 생존 알림으로 상태 확인을 하는 중인 대상(프로세스, 원격 앱이면 {@link #ALIVE_REMOTE}) — 겹쳐 묻지 않게. 루프에서만. */
    private Object aliveProbeFor;
    /**
     * 다음 {@link #spawn} 이 띄우기 전에 {@code health.url} 이 이미 답하는지 볼 것인가 — 새로 시작할 때({@link #doStart})만 켠다. 크래시 뒤
     * 재시작 · 선행 앱 때문의 재시작 · 업데이트는 묻지 않는다(DESIGN §9.8.2). 루프에서만.
     */
    private boolean probeBeforeSpawn;
    private volatile boolean exitLoop;
    private volatile boolean shuttingDown;

    // ── 업데이트 ──
    private volatile boolean busy;
    private volatile boolean checking;
    private volatile Release latest;
    private volatile Instant checkedAt;
    private volatile String checkError;
    private volatile Map<String, String> job;
    private volatile Map<String, String> lastResult = Map.of();
    /** 일반 중지·재시작의 stop-check 대기 상태. 업데이트 job 과 분리해 디스크 복구 포맷을 바꾸지 않는다. */
    private volatile Map<String, String> lifecycleOperation;
    private volatile Map<String, String> lastLifecycleResult = Map.of();
    private volatile Instant lastManualCheck = Instant.EPOCH;
    private volatile boolean cancelRequested;
    /** 업데이트 소스가 바뀔 때마다 늘린다 — 그 전에 시작한 확인의 결과를 버린다. */
    private int sourceGeneration;
    /** 지금 프로세스를 띄울 때의 실행 설정 지문({@link LaunchHashes}). 런처가 띄우지 않은 프로세스면 비어 있다. */
    private volatile Map<String, String> launchHashes = Map.of();
    private final List<CompletableFuture<Void>> checkWaiters = new ArrayList<>();

    Supervisor(AppConfig cfg, Peers peers, Duration tick, ZoneId zone, String appToken) {
        this.cfg = cfg;
        this.layout = new AppLayout(cfg);
        this.peers = peers;
        this.tick = tick;
        this.zone = zone;
        this.appToken = appToken;
        this.runningToken = appToken;    // 다시 붙은 프로세스는 파일에 있던 이 값으로 떴다
    }

    /** 앱 토큰을 바꾼다 — 다음 기동부터 새 값을 넘긴다. 지금 프로세스에는 다시 뜰 때까지 옛 값으로 말한다. */
    void rotateAppToken(String token) {
        this.appToken = token;
    }

    // ═════════════════════════ 바깥에서 부르는 것 ═════════════════════════

    /** 다른 런처가 이 앱을 잡고 있다 — 루프를 돌리지 않고 FAILED 로만 보인다. */
    void markLocked(String problem) {
        this.lockProblem = problem;
        this.state = AppState.FAILED;
        this.reason = problem;
    }

    boolean locked() {
        return lockProblem != null;
    }

    /** 복구·다시 붙기를 하고 루프를 시작한다. */
    void startLoop() {
        if (locked()) return;
        init();
        loopThread = Thread.ofVirtual().name("supervisor-" + cfg.id()).start(this::loop);
    }

    void submit(Runnable r) {
        if (!locked()) queue.add(r);
    }

    <T> CompletableFuture<T> call(Supplier<T> s) {
        CompletableFuture<T> f = new CompletableFuture<>();
        if (locked()) {
            f.completeExceptionally(new IllegalStateException(lockProblem));
            return f;
        }
        queue.add(() -> {
            try {
                f.complete(s.get());
            } catch (RuntimeException e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    /** 루프를 멈춘다. {@code stopApp} 이면 앱도 멈춘다. 돌아오면 루프가 끝난 뒤다. */
    void shutdown(boolean stopApp, Duration wait) {
        shuttingDown = true;
        if (locked() || loopThread == null) return;
        CompletableFuture<Void> done = new CompletableFuture<>();
        queue.add(() -> {
            if (stopApp && proc != null) {
                ProcessControl.stop(cfg, proc, runningToken);
                proc = null;
                writeState();
            }
            exitLoop = true;
            done.complete(null);
        });
        try {
            done.get(wait.toMillis(), TimeUnit.MILLISECONDS);
            loopThread.join(Duration.ofSeconds(5));
        } catch (Exception e) {
            Log.warn(cfg.id(), "supervisor did not stop in time: " + e);
        }
    }

    AppState state() {
        return state;
    }

    boolean busy() {
        return busy;
    }

    boolean desiredStopped() {
        return desiredStopped;
    }

    boolean hasProcess() {
        AppProcess p = proc;
        return p != null && p.alive();
    }

    Release latestRelease() {
        return latest;
    }

    Instant lastManualCheck() {
        return lastManualCheck;
    }

    /** 마지막으로 끝난 확인(어떤 이유로든)의 시각. 아직 없으면 null. */
    Instant lastCheckedAt() {
        return checkedAt;
    }

    String lastCheckError() {
        return checkError;
    }

    // ═════════════════════════ 루프 ═════════════════════════

    private void loop() {
        Instant nextTick = Instant.now();
        while (!exitLoop) {
            try {
                long wait = Math.max(1, Duration.between(Instant.now(), nextTick).toMillis());
                Runnable r = queue.poll(wait, TimeUnit.MILLISECONDS);
                if (r != null) r.run();
                if (!exitLoop && !Instant.now().isBefore(nextTick)) {
                    tickOnce();
                    nextTick = Instant.now().plus(tick);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                Log.error(cfg.id(), "supervisor error: " + e);
            }
        }
    }

    // ═════════════════════════ 초기화 · 복구 · 다시 붙기 ═════════════════════════

    private void init() {
        Map<String, String> st;
        try {
            st = layout.readState();
            lastResult = ConfFile.readState(layout.resultFile());
        } catch (IOException e) {
            st = Map.of();
            Log.warn(cfg.id(), "cannot read state: " + e.getMessage());
        }
        desiredStopped = "stopped".equals(st.get("desired"));
        if (cfg.remote()) {
            initRemote(st);
            return;
        }
        long pid = parseLong(st.get("pid"));
        Path log = st.containsKey("log") && !st.get("log").isBlank() ? Path.of(st.get("log")) : null;
        Optional<AppProcess> adopted = ProcessControl.adopt(pid, st.get("startInstant"), log);
        if (adopted.isPresent()) {
            proc = adopted.get();
            launchHashes = LaunchHashes.fromState(st);
            startedAt = Instant.now();
            nextHealthAt = Instant.now();
            state = AppState.STARTING;
            reason = "adopted running process " + pid;
            Log.info(cfg.id(), "adopted the running process (pid " + pid + ")");
        } else if (pid > 0) {
            Log.info(cfg.id(), "process " + pid + " from the last run is gone");
        }
        if (adopted.isEmpty() && pauses() && !desiredStopped) {
            // 자동 등록 앱은 런처 밖에서 뜬다 — 띄우지 않고 앱이 다시 알려 오기를 기다린다(DESIGN §9.6)
            state = AppState.OFFLINE;
            reason = "not running - waiting for the app to announce itself";
        }
        recoverJob();
        if (cfg.updatable() && !"manual".equals(cfg.update().check().kind())) {
            nextCheckAt = Instant.now().plusSeconds(10);              // 기동 직후 한 번
        }
        writeState();
    }

    /**
     * 원격 앱 — 붙을 프로세스가 없다. 마지막 상태가 멈춤·OFFLINE 이 아니면 바로 상태 확인을 해서 답하면 RUNNING, 시작 대기 시간 안에 답이 없으면
     * OFFLINE 이 된다(DESIGN §9.6).
     */
    private void initRemote(Map<String, String> st) {
        reportedVersion = st.getOrDefault("version", "");
        if (desiredStopped) {
            state = AppState.STOPPED;
            reason = "stopped by request";
        } else if ("offline".equals(st.get("state"))) {
            state = AppState.OFFLINE;
            reason = "not answering - waiting for the app to announce itself";
        } else {
            watchRemote("checking the app after the launcher started");
        }
        if (cfg.updatable() && !"manual".equals(cfg.update().check().kind())) nextCheckAt = Instant.now().plusSeconds(10);
        writeState();
    }

    /** 원격 앱의 새 감시 회차를 시작한다 — STARTING 에서 곧바로 상태 확인. */
    private void watchRemote(String why) {
        remoteSession = new Object();
        startedAt = Instant.now();
        nextHealthAt = Instant.now();
        consecutiveFailures = 0;
        setState(AppState.STARTING, why);
    }

    /** DESIGN §7.9 — 진행 중이던 업데이트를 단계에 따라 이어서 하거나 버린다. */
    private void recoverJob() {
        Map<String, String> j;
        try {
            j = ConfFile.readState(layout.jobFile());
        } catch (IOException e) {
            return;
        }
        if (j.isEmpty()) {
            AppLayout.deleteTree(layout.stagingDir());
            return;
        }
        String version = j.getOrDefault("version", "");
        String stage = j.getOrDefault("stage", "");
        String current;
        try {
            current = layout.current().orElse("");
        } catch (IOException e) {
            current = "";
        }
        if (stage.equals("rolling-back")) {
            Log.info(cfg.id(), "resuming the rollback from " + version + " (interrupted)");
            job = Collections.synchronizedMap(new LinkedHashMap<>(j));
            busy = true;
            queue.add(() -> rollback(job, j.getOrDefault("rollbackReason", "rollback interrupted")));
            return;
        }
        if (stage.equals("switched") || stage.equals("trial") || (!version.isEmpty() && version.equals(current)
                && (stage.equals("stopped") || stage.equals("backed-up") || stage.equals("installed")))) {
            Log.info(cfg.id(), "resuming the trial of " + version + " (interrupted at stage " + stage + ")");
            job = Collections.synchronizedMap(new LinkedHashMap<>(j));
            busy = true;
            queue.add(() -> trial(job, proc != null));
            return;
        }
        Log.info(cfg.id(), "discarding the update to " + version + " interrupted at stage " + stage + " (nothing was switched)");
        if (j.containsKey("id")) DataBackup.deletePartial(cfg.backup().dir(), j.get("id"));
        writeResult("interrupted", version, j.getOrDefault("previous", ""), "launcher stopped at stage " + stage, Map.of(), backupFields(j, null));
        deleteJob();
        AppLayout.deleteTree(layout.stagingDir());
        // 업데이트가 이미 앱을 멈췄으면 이전 버전을 다시 띄운다 — start.on-launcher-start=false 여도(DESIGN §7.9)
        boolean stoppedByUpdate = STOPPED_BY_UPDATE.contains(stage) && Boolean.parseBoolean(j.getOrDefault("wasRunning", "true"));
        if (stoppedByUpdate && proc == null && !desiredStopped && cfg.enabled()) {
            Log.info(cfg.id(), "starting the previous version again - the interrupted update had stopped it");
            submit(this::doStart);
        }
    }

    /** 이 단계에서 끊긴 업데이트는 앱을 멈춰 두었고 포인터는 아직 이전 버전이다. */
    private static final Set<String> STOPPED_BY_UPDATE = Set.of("stopping", "stopped", "backed-up", "installed");

    // ═════════════════════════ 수명주기 명령 (루프에서) ═════════════════════════

    /** 시작 — 선행 앱이 있으면 WAITING 을 거친다. */
    void doStart() {
        if (shuttingDown || busy || state.active() && state != AppState.RESTARTING) return;
        if (!cfg.enabled()) {
            setState(AppState.STOPPED, "disabled (enabled=false)");
            return;
        }
        if (state == AppState.OFFLINE && (cfg.remote() || proc != null && proc.alive())) {
            // 원격 앱 또는 답하지 않던(살아 있는) 프로세스 — 새로 띄우지 않고 감시만 다시 시작한다(DESIGN §9.6)
            desiredStopped = false;
            resumeWatching("monitoring resumed by request");
            writeState();
            return;
        }
        desiredStopped = false;
        if (state == AppState.FAILED || state == AppState.STOPPED || state == AppState.OFFLINE) crashes.clear();
        dependencyHold = false;
        probeBeforeSpawn = true;
        proceedStart();
        writeState();
    }

    private void proceedStart() {
        if (cfg.deps().dependsOn().isEmpty()) spawn();
        else {
            setState(AppState.WAITING, "waiting for dependencies");
            tickWaiting(Instant.now());
        }
    }

    /** 감시를 다시 시작한다 — 프로세스는 그대로(원격 앱이면 새 회차). */
    private void resumeWatching(String why) {
        if (cfg.remote()) {
            watchRemote(why);
            return;
        }
        startedAt = Instant.now();
        nextHealthAt = Instant.now();
        consecutiveFailures = 0;
        setState(AppState.STARTING, why);
    }

    /**
     * 원격 앱의 중지 — 정상 종료 요청만 할 수 있다. 받아들여지면(2xx) STOPPED, 아니면 상태를 그대로 두고 사유를 돌려준다(DESIGN §9.6).
     *
     * @return 받아들여졌으면 null, 아니면 사유
     */
    String doStopRemote() {
        if (state == AppState.STOPPED) return null;
        String bad = ProcessControl.requestRemoteShutdown(cfg, runningToken);
        if (bad != null) return bad;
        desiredStopped = true;
        remoteSession = null;
        setState(AppState.STOPPED, "shutdown requested");
        writeState();
        return null;
    }

    /** 중지 — 정상 종료 → 시간 초과면 강제 종료. */
    void doStop(String why) {
        if (busy) return;
        if (cfg.remote()) {
            String bad = doStopRemote();
            if (bad != null) Log.warn(cfg.id(), "could not stop: " + bad);
            return;
        }
        desiredStopped = true;
        dependencyHold = false;
        bouncedDeps.clear();
        if (proc != null) {
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
        }
        setState(AppState.STOPPED, why);
        writeState();
    }

    void doRestart() {
        if (busy) return;
        if (proc != null) {
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
        }
        setState(AppState.STOPPED, "restarting by request");
        doStart();
    }

    /**
     * 앱이 요청한 재시작 — 요청을 받고 {@code APP_RESTART_DELAY} 뒤에 온다. 그 사이 관리자가 멈췄거나(멈춘 앱을 되살리지 않는다), 프로세스가
     * 없어졌거나, 업데이트가 시작됐으면 하지 않고 로그만 남긴다.
     */
    void doRestartRequestedByApp() {
        if (busy) {
            Log.info(cfg.id(), "restart requested by the app skipped - an update started meanwhile");
            return;
        }
        if (desiredStopped || proc == null) {
            Log.info(cfg.id(), "restart requested by the app skipped - the app was stopped meanwhile (" + state.lower() + ")");
            return;
        }
        startLifecycle("restart", "restarting by request", false, "app");
    }

    /** 선행 앱의 상태 변화 — {@code depends-on.on-failure}. */
    void onDependencyChanged(String dep, boolean up) {
        OnDependencyFailure policy = cfg.deps().onFailure();
        if (busy) return;
        if (!up) {
            if (policy == OnDependencyFailure.STOP && proc != null) {
                Log.info(cfg.id(), "dependency " + dep + " is down - stopping (depends-on.on-failure=stop)");
                ProcessControl.stop(cfg, proc, runningToken);
                proc = null;
                dependencyHold = true;
                setState(AppState.WAITING, "dependency " + dep + " is down");
                writeState();
            } else if (policy == OnDependencyFailure.RESTART && (state == AppState.RUNNING || state == AppState.UNHEALTHY
                    || state == AppState.STARTING)) {
                bouncedDeps.add(dep);
            }
            return;
        }
        if (policy == OnDependencyFailure.RESTART && bouncedDeps.remove(dep) && proc != null
                && (state == AppState.RUNNING || state == AppState.UNHEALTHY)) {
            Log.info(cfg.id(), "dependency " + dep + " is back - restarting (depends-on.on-failure=restart)");
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
            spawn();
        }
        if (state == AppState.WAITING) tickWaiting(Instant.now());
    }

    // ═════════════════════════ 주기 작업 ═════════════════════════

    private void tickOnce() {
        Instant now = Instant.now();
        expireStopNotice(now);
        switch (state) {
            case WAITING -> tickWaiting(now);
            case STARTING -> tickStarting(now);
            case RUNNING, UNHEALTHY -> tickRunning(now);
            case RESTARTING -> {
                if (restartAt != null && !now.isBefore(restartAt)) proceedStart();
            }
            case OFFLINE -> {
                // 감시는 멈췄다 — 남겨 둔(답하지 않던) 프로세스가 끝나면 놓기만 한다
                AppProcess p = proc;
                if (p != null && !p.alive()) {
                    StopNotice n = noticeFor(p);
                    String clean = n == null ? null : cleanExit(p, n);
                    stopNotice = null;
                    proc = null;
                    if (clean != null && !cfg.restart().onCleanExit()) {
                        desiredStopped = true;
                        setState(AppState.STOPPED, clean);
                    } else {
                        Log.info(cfg.id(), "the unresponsive process " + p.pid() + " has exited");
                    }
                    writeState();
                }
            }
            default -> {
            }
        }
        if (cfg.updatable() && state != AppState.OFFLINE && !busy && !checking && nextCheckAt != null && !now.isBefore(nextCheckAt)) {
            startCheck();
        }
    }

    private void tickWaiting(Instant now) {
        List<String> missing = new ArrayList<>();
        for (String d : cfg.deps().dependsOn()) {
            if (peers.stateOf(d) != AppState.RUNNING) missing.add(d);
        }
        waitingFor = List.copyOf(missing);
        if (missing.isEmpty()) {
            dependencyHold = false;
            spawn();
            return;
        }
        if (!dependencyHold && Duration.between(phaseSince, now).compareTo(cfg.deps().timeout()) > 0) {
            List<String> disabled = missing.stream().filter(d -> !peers.enabled(d)).toList();
            setState(AppState.FAILED, (disabled.isEmpty() ? "dependency-timeout: waiting for " : "dependency-disabled: ")
                    + String.join(", ", disabled.isEmpty() ? missing : disabled));
        }
    }

    private void tickStarting(Instant now) {
        if (!cfg.remote() && !proc.alive()) {
            processExited();
            return;
        }
        if (cfg.health().url() != null) {
            if (!now.isBefore(nextHealthAt)) startHealthCheck();
        } else if (Duration.between(startedAt, now).compareTo(cfg.health().readyDelay()) >= 0) {
            becomeRunning();
            return;
        }
        if (Duration.between(startedAt, now).compareTo(cfg.health().startupTimeout()) > 0 && noticeFor(healthTarget()) == null) {
            Log.warn(cfg.id(), "not healthy within health.startup-timeout (" + Durations.format(cfg.health().startupTimeout()) + ")");
            if (pauses()) {
                goOffline("not healthy within health.startup-timeout");   // 런처 밖에서 뜬 프로세스일 수 있다 — 죽이지 않는다
                return;
            }
            ProcessControl.kill(proc);
            proc = null;
            crash("startup-timeout");
        }
    }

    private void becomeRunning() {
        consecutiveFailures = 0;
        nextHealthAt = Instant.now().plus(cfg.health().interval());
        setState(AppState.RUNNING, "healthy");
    }

    private void tickRunning(Instant now) {
        if (!cfg.remote() && !proc.alive()) {
            processExited();
            return;
        }
        if (cfg.health().url() == null || now.isBefore(nextHealthAt)) return;
        startHealthCheck();
    }

    /**
     * health 요청을 루프 밖(가상 스레드)에서 보낸다 — 느린 앱이 이 앱의 중지·재시작·업데이트 명령을 {@code health.timeout} 만큼 붙잡지
     * 않게. 결과는 루프로 돌아와 {@link #onHealth} 가 처리한다. 지금 프로세스에 대해 이미 묻는 중이면 또 묻지 않는다.
     */
    private void startHealthCheck() {
        Object p = healthTarget();
        if (p == null || healthFor == p) return;
        healthFor = p;
        Thread.ofVirtual().name("health-" + cfg.id()).start(() -> {
            HealthChecker.Result r = HealthChecker.check(cfg.health().url(), cfg.health().timeout());
            submit(() -> onHealth(p, r));
        });
    }

    /**
     * health 결과(루프에서). 그 사이 프로세스가 바뀌었거나(중지·재시작) 죽었으면 버린다. 업데이트를 준비하는 동안(받기·검증·정지 확인 대기 —
     * 앱은 그대로 돈다)에도 평소처럼 처리한다: 결과를 버리면 다음 확인 시각이 그대로라 tick 마다 다시 묻게 되고, 대기 중에 멈춘 앱도 알아채지 못한다.
     */
    private void onHealth(Object p, HealthChecker.Result r) {
        if (healthFor == p) healthFor = null;
        if (p != healthTarget()) return;
        if (p instanceof AppProcess ap && !ap.alive()) return;   // 죽은 프로세스는 다음 tick 이 크래시로 다룬다
        StopNotice n = noticeFor(p);
        if (n != null && !r.ok() && (state == AppState.STARTING || state == AppState.RUNNING || state == AppState.UNHEALTHY)) {
            lastHealth = r;
            if (cfg.remote()) remoteShutItselfDown(n);       // 예고 뒤 첫 무응답 = 앱이 내려갔다(원격은 프로세스를 볼 수 없다)
            // 같은 PC: 예고 시간 동안은 무응답을 세지 않는다 — 판정은 프로세스 종료(tick)가 한다
            else nextHealthAt = Instant.now().plus(noticePoll());
            return;
        }
        switch (state) {
            case STARTING -> {
                lastHealth = r;
                nextHealthAt = Instant.now().plus(min(cfg.health().interval(), Duration.ofSeconds(1)));
                if (r.ok()) becomeRunning();
            }
            case RUNNING, UNHEALTHY -> {
                lastHealth = r;
                nextHealthAt = Instant.now().plus(cfg.health().interval());
                runningHealthResult(r);
            }
            default -> {
                // 그 사이 멈췄다
            }
        }
        if (n != null && cfg.remote()) nextHealthAt = Instant.now().plus(noticePoll());
    }

    private void runningHealthResult(HealthChecker.Result r) {
        if (r.ok()) {
            consecutiveFailures = 0;
            if (state == AppState.UNHEALTHY) setState(AppState.RUNNING, "healthy again");
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures < cfg.health().failureThreshold()) return;
        String why = "health failed " + consecutiveFailures + " times (" + r.error() + ")";
        if (pauses()) {
            goOffline(why);
            return;
        }
        if (cfg.health().onFailure() == OnHealthFailure.RESTART) {
            Log.warn(cfg.id(), why + " - restarting");
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
            crash("health-failed");
        } else if (state != AppState.UNHEALTHY) {
            setState(AppState.UNHEALTHY, why);
        }
    }

    private void processExited() {
        AppProcess p = proc;
        StopNotice n = noticeFor(p);
        stopNotice = null;
        proc = null;
        var code = p.exitCode();
        String clean = cleanExit(p, n);
        if (clean != null && !cfg.restart().onCleanExit()) {
            desiredStopped = true;
            setState(AppState.STOPPED, clean);
            writeState();
            return;
        }
        String why = code.isPresent() ? "exited with code " + code.getAsInt() + (n == null ? "" : " after announcing its shutdown")
                : n != null ? "exited after announcing its shutdown" : "exited (exit code unknown - adopted process)";
        if (pauses()) {
            goOffline(why);
            return;
        }
        crash(why);
    }

    // ═════════════════════════ 띄우기 전 점유 확인 (DESIGN §9.8.2) ═════════════════════════

    /** 점유 확인 한 번의 상한 — {@code health.timeout} 이 더 짧으면 그것. 아무것도 없으면 연결 거절로 곧바로 끝난다. */
    static final Duration PROBE_LIMIT = Duration.ofSeconds(2);

    /** {@code health.url} 이 이미 200 으로 답하는가 — 이 앱이 런처 밖에서 돌고 있다. {@code health.url} 이 없으면 false. 어느 스레드에서나. */
    static boolean alreadyAnswering(AppConfig cfg) {
        if (cfg.health().url() == null) return false;
        return HealthChecker.check(cfg.health().url(), min(PROBE_LIMIT, cfg.health().timeout())).ok();
    }

    // ═════════════════════════ 앱의 종료 예고 (DESIGN §9.8.1) ═════════════════════════

    /** 원격 앱이 예고 뒤 답하지 않을 때까지 상태를 묻는 간격의 상한 — {@code health.interval} 이 더 짧으면 그것. */
    static final Duration NOTICE_POLL = Duration.ofSeconds(2);

    private record StopNotice(Object target, Instant at, String why, String reasonBefore) {
        String detail() {
            return why.isEmpty() ? "" : ": " + why;
        }
    }

    /**
     * 앱이 종료를 예고했다({@code POST /apps/{id}/lifecycle}, event=stopping). 알림은 힌트다 — 상태는 런처의 확인으로만 바꾼다: 같은 PC 면 프로세스
     * 종료를, 원격이면 상태 확인의 첫 무응답을 기다린다. 런처가 그 앱을 멈추는 중이거나 감시하지 않는 상태면 받기만 한다. 루프에서.
     *
     * @param pid 같은 PC 앱의 pid — 지금 프로세스가 아니면 409. 원격 앱은 쓰지 않는다
     */
    OpResult stoppingNotice(long pid, String why) {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("event", "stopping");
        rec.put("at", Instant.now().toString());
        rec.put("pid", cfg.remote() || pid <= 0 ? null : pid);
        rec.put("reason", why);
        lastLifecycle = rec;
        if (busy) return ignored("an update is in progress - the launcher stops the app itself");
        Object target = healthTarget();
        boolean watched = state == AppState.STARTING || state == AppState.RUNNING || state == AppState.UNHEALTHY;
        if (cfg.remote()) {
            if (target == null || !watched) return ignored("not watching it (" + state.lower() + ")");
        } else {
            AppProcess p = proc;
            if (p == null || !p.alive()) return ignored("no running process (" + state.lower() + ")");
            if (p.pid() != pid) {
                return OpResult.error(409, "pid-mismatch", "process " + pid + " is not the one the launcher watches (pid " + p.pid() + ")");
            }
            if (!watched && state != AppState.OFFLINE) return ignored(state.lower());
        }
        if (noticeFor(target) != null) return OpResult.accepted("already noted");
        stopNotice = new StopNotice(target, Instant.now(), why, reason);
        reason = "the app announced its shutdown" + (why.isEmpty() ? "" : " (" + why + ")");
        Log.info(cfg.id(), reason + " - " + (cfg.remote() ? "confirming with health checks" : "waiting for the process to exit")
                + " for up to " + Durations.format(cfg.shutdown().timeout()));
        if (cfg.remote()) nextHealthAt = Instant.now();
        return OpResult.accepted("noted - the launcher confirms the shutdown itself");
    }

    // ═════════════════════════ 앱의 생존 알림 (DESIGN §9.8.3) ═════════════════════════

    private static final Object ALIVE_REMOTE = new Object();

    /**
     * 앱이 살아 있다고 알렸다({@code event=alive}). 감시 중이면 아무것도 하지 않는다 — 상태 확인 결과를 대신하지 않는다. 감시를 멈춘
     * {@code OFFLINE} 이면 곧바로 상태 확인을 한 번 하고(루프 밖에서) 답하면 감시를 다시 시작한다. {@code STOPPED} 는 사람의 뜻이라 바꾸지 않는다.
     * 루프에서.
     *
     * @param pid 같은 PC 앱의 pid — 런처가 아는 프로세스가 아니면 409. 원격 앱은 쓰지 않는다
     */
    OpResult aliveNotice(long pid) {
        lastAliveAt = Instant.now();
        if (busy) return monitored("an update is in progress");
        boolean watched = state == AppState.STARTING || state == AppState.RUNNING || state == AppState.UNHEALTHY;
        Object target;
        if (cfg.remote()) {
            target = ALIVE_REMOTE;
        } else {
            AppProcess p = proc;
            if (p == null || !p.alive()) {
                return OpResult.error(409, "pid-mismatch", "the launcher has no running process for " + cfg.id() + " (" + state.lower() + ")");
            }
            if (p.pid() != pid) {
                return OpResult.error(409, "pid-mismatch", "process " + pid + " is not the one the launcher watches (pid " + p.pid() + ")");
            }
            target = p;
        }
        if (watched) return monitored("watching it");
        if (state != AppState.OFFLINE) return new OpResult(200, "not-monitored", "not watching it (" + state.lower() + ")", Map.of());
        if (aliveProbeFor == target) return new OpResult(202, "checking", "already checking the app", Map.of());
        if (cfg.health().url() == null) {
            // 같은 PC 이고 상태 확인 URL 이 없다 — 살아 있는 프로세스가 판정의 전부다
            resumeWatching("the app is alive again (alive notice) - monitoring resumed");
            writeState();
            return monitored("monitoring resumed");
        }
        aliveProbeFor = target;
        AppConfig c = cfg;
        Thread.ofVirtual().name("alive-" + c.id()).start(() -> {
            HealthChecker.Result r = HealthChecker.check(c.health().url(), c.health().timeout());
            submit(() -> aliveProbed(target, r));
        });
        return new OpResult(202, "checking", "the launcher checks the app and resumes monitoring if it answers", Map.of());
    }

    /** 생존 알림 뒤의 상태 확인 결과 — 그 사이 상태나 프로세스가 바뀌었으면 버린다. 루프에서. */
    private void aliveProbed(Object target, HealthChecker.Result r) {
        if (aliveProbeFor == target) aliveProbeFor = null;
        if (state != AppState.OFFLINE || (!cfg.remote() && proc != target)) return;
        if (!r.ok()) {
            Log.info(cfg.id(), "the app says it is alive but health.url does not answer (" + r.error() + ") - still offline");
            return;
        }
        Log.info(cfg.id(), "the app is alive again (alive notice) - monitoring resumed");
        resumeWatching("the app is alive again (alive notice) - monitoring resumed");
        writeState();
    }

    private static OpResult monitored(String why) {
        return new OpResult(200, "monitored", why, Map.of());
    }

    private static OpResult ignored(String why) {
        return new OpResult(202, "ignored", "noted but nothing to do: " + why, Map.of());
    }

    /** 이 대상에 대한 유효한 예고, 없으면 null. */
    private StopNotice noticeFor(Object target) {
        StopNotice n = stopNotice;
        return n != null && target != null && n.target() == target ? n : null;
    }

    /** 대상이 바뀐 예고는 버리고, {@code shutdown.timeout} 안에 끝나지 않은 예고는 버리고 평소 감시로 돌아간다. */
    private void expireStopNotice(Instant now) {
        StopNotice n = stopNotice;
        if (n == null) return;
        if (n.target() != healthTarget()) {
            stopNotice = null;
            return;
        }
        if (!now.isBefore(n.at().plus(cfg.shutdown().timeout()))) {
            stopNotice = null;
            Log.warn(cfg.id(), "the app announced its shutdown but is still " + (cfg.remote() ? "answering" : "running") + " after "
                    + Durations.format(cfg.shutdown().timeout()) + " - watching it as usual");
            if (reason.startsWith("the app announced its shutdown")) reason = n.reasonBefore();
        }
    }

    /**
     * 끝난 프로세스가 스스로 정상 종료했으면 그 사유, 아니면 null — 종료 코드를 알면 코드가 이긴다(0 만 정상). 모르면(다시 붙은 프로세스) 앱의
     * 예고가 있을 때만 정상이다.
     */
    private static String cleanExit(AppProcess p, StopNotice n) {
        var code = p.exitCode();
        if (code.isPresent()) {
            if (code.getAsInt() != 0) return null;
            return "exited normally (code 0)" + (n == null ? "" : " after announcing its shutdown" + n.detail());
        }
        return n == null ? null : "the app shut itself down (announced" + n.detail() + ")";
    }

    /** 원격 앱이 예고 뒤 답하지 않는다 — 스스로 내려갔다. 다시 실행되면 등록 요청으로 다시 붙는다. */
    private void remoteShutItselfDown(StopNotice n) {
        stopNotice = null;
        remoteSession = null;
        consecutiveFailures = 0;
        desiredStopped = true;
        setState(AppState.STOPPED, "the app shut itself down (announced" + n.detail() + ", then stopped answering)");
        writeState();
    }

    private Duration noticePoll() {
        return min(NOTICE_POLL, cfg.health().interval());
    }

    /**
     * 죽었을 때 다시 띄우지 않고 감시를 멈추는가 — {@code on-down=pause}(자동 등록 앱의 기본), 또는 런처가 띄울 수 없는 앱(원격 · 승인 전).
     */
    private boolean pauses() {
        return cfg.registration().onDown() == OnDown.PAUSE || !cfg.launchable();
    }

    /**
     * OFFLINE — 상태 확인과 업데이트 확인을 멈추고 다시 띄우지 않는다. 답하지 않을 뿐 살아 있는 프로세스는 죽이지 않고 종료만 지켜본다. 앱이 다시
     * 알려 오거나(등록 요청) 관리자가 start 하면 풀린다(DESIGN §9.6).
     */
    private void goOffline(String why) {
        consecutiveFailures = 0;
        restartAt = null;
        remoteSession = null;
        AppProcess p = proc;
        String left = p != null && p.alive() ? " - process " + p.pid() + " left running" : "";
        setState(AppState.OFFLINE, why + left + " - monitoring paused until the app announces itself");
        writeState();
    }

    /** 원격 앱이면 감시 회차, 아니면 지금 프로세스. */
    private Object healthTarget() {
        return cfg.remote() ? remoteSession : proc;
    }

    private void crash(String why) {
        Instant now = Instant.now();
        crashes.addLast(now);
        while (!crashes.isEmpty() && Duration.between(crashes.peekFirst(), now).compareTo(cfg.restart().crashWindow()) >= 0) {
            crashes.pollFirst();
        }
        if (crashes.size() >= cfg.restart().crashLimit()) {
            setState(AppState.FAILED, "crashed " + crashes.size() + " times within " + Durations.format(cfg.restart().crashWindow())
                    + " (last: " + why + ") - start it manually");
        } else {
            restartAt = now.plus(cfg.restart().delay());
            setState(AppState.RESTARTING, why + " - restarting in " + Durations.format(cfg.restart().delay()));
        }
        writeState();
    }

    // ═════════════════════════ 프로세스 띄우기 ═════════════════════════

    private void spawn() {
        if (shuttingDown) return;
        if (!cfg.launchable()) {
            // 원격 앱이거나 승인 전 — 런처가 띄우지 않는다(요청이면 AppManager 가 409 로 먼저 거른다)
            goOffline(cfg.remote() ? "cannot start an app on another PC" : "not approved - the launcher does not start it (launcher --ctl approve "
                    + cfg.id() + ")");
            return;
        }
        if (probeBeforeSpawn) {
            probeBeforeSpawn = false;
            if (alreadyAnswering(cfg)) {
                // 런처 밖에서 이미 돈다 — 또 띄우면 포트를 두고 다투다 크래시를 거듭한다. 그 앱이 등록 요청을 보내면 붙는다(DESIGN §9.8.2)
                Log.warn(cfg.id(), "health.url " + cfg.health().url() + " already answers - not starting another copy");
                goOffline("already answering on health.url - started outside the launcher? not starting another copy");
                return;
            }
        }
        try {
            Optional<Path> jar = ensureJar();
            if (jar.isEmpty()) return;
            startProcess(jar.get());
            nextHealthAt = startedAt;
            consecutiveFailures = 0;
            setState(AppState.STARTING, "started (pid " + proc.pid() + ")");
            writeState();
        } catch (IOException e) {
            setState(AppState.FAILED, "cannot start: " + e.getMessage());
        } catch (RuntimeException e) {
            // 예상 못 한 예외도 상태로 남긴다 — 새어 나가면 앱이 아무 표시 없이 멈춘 채로 남는다
            setState(AppState.FAILED, "cannot start: " + e);
        }
    }

    /** 실행할 jar. 업데이트 앱인데 아직 설치된 버전이 없으면 home 의 {@code jar.name} 모양 파일을 첫 버전으로 설치한다. */
    private Optional<Path> ensureJar() throws IOException {
        Optional<Path> jar = layout.runJar();
        if (jar.isPresent() && Files.isRegularFile(jar.get())) return jar;
        if (cfg.fixedJar()) {
            setState(AppState.FAILED, "jar.path does not exist: " + cfg.run().jarPath());
            return Optional.empty();
        }
        if (jar.isPresent()) {
            setState(AppState.FAILED, "current.txt points to a missing jar: " + jar.get());
            return Optional.empty();
        }
        Optional<Path> found = findBootstrapJar();
        if (found.isEmpty()) {
            setState(AppState.FAILED, "no version installed - put " + cfg.run().jarName() + " in " + layout.home() + " or apply an update");
            return Optional.empty();
        }
        String v = versionFromName(found.get().getFileName().toString());
        layout.install(v, found.get(), true);
        layout.setCurrent(v);
        Log.info(cfg.id(), "installed " + v + " from " + found.get() + " as the first version");
        return layout.runJar();
    }

    private Optional<Path> findBootstrapJar() throws IOException {
        if (!Files.isDirectory(layout.home())) return Optional.empty();
        try (Stream<Path> files = Files.list(layout.home())) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> versionFromName(f.getFileName().toString()) != null)
                    .max((a, b) -> Version.parse(versionFromName(a.getFileName().toString())).orElseThrow()
                            .compareTo(Version.parse(versionFromName(b.getFileName().toString())).orElseThrow()));
        }
    }

    private String versionFromName(String name) {
        String t = cfg.run().jarName();
        int i = t.indexOf("{version}");
        String pre = t.substring(0, i);
        String post = t.substring(i + "{version}".length());
        if (!name.startsWith(pre) || !name.endsWith(post) || name.length() <= pre.length() + post.length()) return null;
        String v = name.substring(pre.length(), name.length() - post.length());
        Matcher m = VERSION_IN_NAME.matcher(v);
        // 폴더 이름 검사만 통과하고 버전으로는 읽히지 않는 이름(숫자 10자리 등)은 후보에서 뺀다 — 비교하다 터지지 않게
        return m.matches() && Version.isSafeFolderName(v) && Version.parse(v).isPresent() ? v : null;
    }

    /** 프로세스를 띄운다 — 지금의 앱 토큰을 넘기고, 이 프로세스와 말할 때 쓸 토큰으로 기억한다. */
    private void startProcess(Path jar) throws IOException {
        String token = appToken;
        proc = ProcessControl.start(cfg, jar, layout.logsDir(), launcherEnv(token), peers.logKeepDays(),
                peers.inheritedEnvToDrop());
        launchHashes = LaunchHashes.of(cfg, jar);
        runningToken = token;
        startedAt = Instant.now();
    }

    private Map<String, String> launcherEnv(String token) throws IOException {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("LAUNCHER_APP_ID", cfg.id());
        env.put("LAUNCHER_APP_VERSION", layout.runVersion());
        boolean tokenGiven = token != null && (cfg.appApiOn() || cfg.shutdown().url() != null
                || (cfg.updatable() && cfg.stopCheck().url() != null));
        if (tokenGiven) env.put("LAUNCHER_APP_TOKEN", token);
        if (cfg.appApiOn() && peers.apiUrl() != null) env.put("LAUNCHER_API_URL", peers.apiUrl());
        // 토큰을 받는 모든 앱 — 종료 예고를 보낼 곳(DESIGN §9.8.4). LAUNCHER_API_URL 과 따로 두는 것은, 그 값이 있으면 연동 라이브러리가
        // 앱용 API 를 쓸 수 있는 것으로 보기 때문이다(앱용 API 가 꺼진 앱의 업데이트 카드가 거절만 받게 된다)
        if (tokenGiven && peers.apiUrl() != null) env.put("LAUNCHER_LIFECYCLE_URL", peers.apiUrl());
        return env;
    }

    // ═════════════════════════ 업데이트 확인 ═════════════════════════

    /** 확인을 시작한다(이미 진행 중이면 그 결과를 함께 기다린다). 돌아온 future 는 결과가 저장되면 끝난다. */
    CompletableFuture<Void> requestCheck(boolean manual) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        submit(() -> {
            if (manual) lastManualCheck = Instant.now();
            checkWaiters.add(f);
            if (!checking) startCheck();
        });
        return f;
    }

    private void startCheck() {
        checking = true;
        scheduleNextCheck();
        int generation = sourceGeneration;
        AppConfig c = cfg;
        Thread.ofVirtual().name("check-" + c.id()).start(() -> {
            Release found = null;
            String error = null;
            try {
                found = UpdateSource.of(c).latest().orElse(null);
            } catch (IOException | RuntimeException e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            Release r = found;
            String err = error;
            submit(() -> finishCheck(r, err, generation));
        });
    }

    private void finishCheck(Release found, String error, int generation) {
        checking = false;
        if (generation != sourceGeneration) {
            // 확인하는 사이 업데이트 소스가 바뀌었다 — 옛 소스의 결과는 버리고 새 소스로 다시 확인한다(기다리는 쪽은 그 결과를 받는다)
            if (cfg.updatable()) startCheck();
            else {
                checkWaiters.forEach(w -> w.complete(null));
                checkWaiters.clear();
            }
            return;
        }
        checkedAt = Instant.now();
        checkError = error;
        if (error == null) latest = found;
        if (error != null) Log.warn(cfg.id(), "update check failed: " + error);
        else if (available()) Log.info(cfg.id(), "update available: " + found.version() + " (running " + currentVersionText() + ")");
        checkWaiters.forEach(w -> w.complete(null));
        checkWaiters.clear();
        if (error == null && cfg.update().autoApply() && cfg.launchable() && available() && !busy && depsRunning()) {
            Log.info(cfg.id(), "update.apply=auto - applying " + found.version());
            startUpdate(found, false);
        }
    }

    private void scheduleNextCheck() {
        AppConfig.Schedule s = cfg.update().check();
        Instant now = Instant.now();
        nextCheckAt = switch (s.kind()) {
            case "interval" -> now.plus(s.interval());
            case "cron" -> Cron.parse(s.cron()).next(ZonedDateTime.now(zone)).toInstant();
            default -> null;
        };
    }

    boolean available() {
        Release r = latest;
        if (r == null) return false;
        if (cfg.remote() && Version.parse(reportedVersion).isEmpty()) return false;   // 그 PC 의 버전을 모르면 판정하지 않는다
        Optional<Version> cur = Version.parse(currentVersionText());
        return cur.isEmpty() || r.version().compareTo(cur.get()) > 0;
    }

    private String currentVersionText() {
        if (cfg.remote()) return reportedVersion;
        try {
            return layout.current().orElse("");
        } catch (IOException e) {
            return "";
        }
    }

    boolean depsRunning() {
        return cfg.deps().dependsOn().stream().allMatch(d -> peers.stateOf(d) == AppState.RUNNING);
    }

    // ═════════════════════════ 업데이트 적용 (DESIGN §7) ═════════════════════════

    /**
     * 루프에서 — 받기·검증·정지 확인·pre-update hook·공간 확인을 별도 스레드로 시작한다.
     *
     * @param force 정지 확인 대기를 건너뛴다(관리자 API 만)
     */
    void startUpdate(Release rel, boolean force) {
        if (busy) return;
        busy = true;
        cancelRequested = false;
        String previous = currentVersionText();
        Map<String, String> j = Collections.synchronizedMap(new LinkedHashMap<>());
        j.put("id", rel.version() + "-" + JOB_TIME.format(ZonedDateTime.now(zone)));
        j.put("version", rel.version().toString());
        j.put("previous", previous);
        j.put("stage", "downloading");
        j.put("wasRunning", String.valueOf(proc != null || state.active()));
        j.put("force", String.valueOf(force));
        j.put("startedAt", Instant.now().toString());
        job = j;
        writeJob();
        Log.info(cfg.id(), "updating " + (previous.isEmpty() ? "(none)" : previous) + " -> " + rel.version() + (force ? " (force)" : ""));
        Thread.ofVirtual().name("update-" + cfg.id()).start(() -> prepare(rel, j));
    }

    /** 정지 확인 대기 중이면 취소를 요청한다(대기 루프가 곧 알아챈다). 대기 중이 아니면 false. */
    boolean requestCancel() {
        Map<String, String> j = job;
        if (j == null || !"waiting-stop".equals(j.get("stage"))) return false;
        cancelRequested = true;
        return true;
    }

    /** 일반 중지·재시작의 정지 확인 대기 중이면 취소를 요청한다. 앱은 자신이 요청한 재시작만 취소할 수 있다. */
    boolean requestLifecycleCancel(boolean appCaller) {
        Map<String, String> op = lifecycleOperation;
        if (op == null || !"waiting-stop".equals(op.get("stage"))) return false;
        if (appCaller && (!"app".equals(op.get("requestedBy")) || !"restart".equals(op.get("operation")))) return false;
        cancelRequested = true;
        return true;
    }

    boolean appLifecycleCancellable() {
        Map<String, String> op = lifecycleOperation;
        return op != null && "app".equals(op.get("requestedBy")) && "restart".equals(op.get("operation"));
    }

    /** 작업 스레드 — 앱은 아직 그대로 돈다. */
    private void prepare(Release rel, Map<String, String> j) {
        Path jar = layout.stagingDir().resolve(rel.jarName());
        Path sha = layout.stagingDir().resolve(rel.jarName() + ".sha256");
        try {
            Files.createDirectories(layout.stagingDir());
            UpdateSource.of(cfg).download(rel, jar, sha, cfg.update().maxBytes());
            stage(j, "downloaded");
            String bad = Verifier.verify(cfg, rel, jar, sha);
            if (bad != null) {
                submit(() -> finishRejected(j, bad, false));
                return;
            }
            stage(j, "verified");
        } catch (IOException | RuntimeException e) {
            submit(() -> finishRejected(j, "download-failed: " + (e.getMessage() == null ? e : e.getMessage()), false));
            return;
        }
        String notReady = waitUntilStoppable(j, j.get("version"), Boolean.parseBoolean(j.get("force")), true);
        if (notReady != null) {
            if (notReady.isEmpty()) {
                busy = false;                         // 런처가 멈추는 중 — waiting-stop 으로 남아 다음 기동에 버려진다
                return;
            }
            submit(() -> finishRejected(j, notReady, false));
            return;
        }
        HookRunner.Result hook = HookRunner.run(cfg, "pre-update", cfg.hooks().preUpdate(), vars(j), peers.inheritedEnvToDrop());
        if (cfg.hooks().preUpdate() != null) HookRunner.log(cfg, "pre-update", hook);
        if (!hook.ok()) {
            submit(() -> finishRejected(j, "pre-update-hook-failed: " + hook.message(), false));
            return;
        }
        j.put("hook.pre-update", cfg.hooks().preUpdate() == null ? "none" : "ok");
        if (cfg.backup().enabled()) {
            try {
                long size = DataBackup.sizeOf(cfg.backup().paths());
                long need = DataBackup.required(size);
                long free = DataBackup.usableSpace(cfg.backup().dir());
                if (need > free) {
                    submit(() -> finishRejected(j, "no-space-for-backup: needs " + mb(need) + " MB, " + mb(free) + " MB free in "
                            + cfg.backup().dir(), false));
                    return;
                }
            } catch (IOException | RuntimeException e) {
                submit(() -> finishRejected(j, "no-space-for-backup: cannot measure (" + e.getMessage() + ")", false));
                return;
            }
        }
        stage(j, "prepared");
        submit(() -> switchOver(rel, j, jar));
    }

    /**
     * DESIGN §7.3 — {@code stop-check.url} 에 {@code ready:true} 가 나올 때까지 {@code stop-check.interval} 마다 묻는다.
     *
     * @return 진행해도 되면 null, 거절 사유(busy-timeout · cancelled), 런처가 멈추는 중이면 빈 문자열
     */
    private String waitUntilStoppable(Map<String, String> details, String version, boolean force, boolean updateJob) {
        AppConfig.StopCheck sc = cfg.stopCheck();
        boolean appRunning = proc != null && proc.alive();
        if (sc.url() == null || !appRunning || force) return null;
        Instant since = Instant.now();
        Instant deadline = sc.unlimited() ? null : since.plus(sc.timeout());
        String lastReason = "";
        boolean first = true;
        while (true) {
            if (shuttingDown) return "";
            if (cancelRequested) return "cancelled" + (lastReason.isEmpty() ? "" : " (app said: " + lastReason + ")");
            AppProcess p = proc;
            if (p == null || !p.alive()) return null;                // 앱이 이미 멈췄다 — 물을 상대가 없다
            StopChecker.Answer a = StopChecker.ask(sc.url(), version, runningToken, cfg.health().timeout());
            if (a.ready()) {
                if (!first) Log.info(cfg.id(), "the app is ready to stop - continuing " + (updateJob ? "the update"
                        : details.getOrDefault("operation", "the lifecycle request")));
                return null;
            }
            if (first || !a.reason().equals(lastReason)) {
                Log.info(cfg.id(), "waiting until the app can stop: " + (a.reason().isEmpty() ? "(no reason given)" : a.reason()));
            }
            lastReason = a.reason();
            details.put("waitReason", lastReason);
            if (first) {
                // 첫 "아직 안 됨" 에서야 대기 단계로 — 처음부터 준비됐으면 대기 단계를 보이지 않는다, 보일 때는 늘 사유가 있다
                details.put("waitingSince", since.toString());
                if (deadline != null) details.put("waitDeadline", deadline.toString());
                if (updateJob) stage(details, "waiting-stop");
                else details.put("stage", "waiting-stop");
            } else {
                if (updateJob) writeJob();
            }
            first = false;
            Instant next = Instant.now().plus(sc.interval());
            while (Instant.now().isBefore(next)) {
                if (shuttingDown || cancelRequested) break;
                if (deadline != null && !Instant.now().isBefore(deadline)) break;
                sleep(WAIT_SLICE);
            }
            if (deadline != null && !Instant.now().isBefore(deadline) && !cancelRequested && !shuttingDown) {
                return "busy-timeout: the app was not ready to stop within " + Durations.format(sc.timeout())
                        + (lastReason.isEmpty() ? "" : " (last: " + lastReason + ")");
            }
        }
    }

    /**
     * 일반 중지·재시작을 stop-check 와 함께 시작한다. 호출은 supervisor 루프에서 한다.
     *
     * @return 최종 상태를 기다릴 수 있는 future
     */
    CompletableFuture<String> startLifecycle(String operation, String why, boolean force, String requestedBy) {
        if (busy) return CompletableFuture.completedFuture("busy");
        busy = true;
        cancelRequested = false;
        Map<String, String> op = Collections.synchronizedMap(new LinkedHashMap<>());
        op.put("operation", operation);
        op.put("requestedBy", requestedBy);
        op.put("stage", "checking-stop");
        op.put("force", String.valueOf(force));
        op.put("startedAt", Instant.now().toString());
        lifecycleOperation = op;
        CompletableFuture<String> done = new CompletableFuture<>();
        Thread.ofVirtual().name("lifecycle-" + operation + "-" + cfg.id()).start(() -> {
            String failure = waitUntilStoppable(op, currentVersionText(), force, false);
            if (failure != null) {
                submit(() -> finishLifecycle(op, failure, done));
                return;
            }
            submit(() -> runLifecycle(op, why, done));
        });
        return done;
    }

    private void runLifecycle(Map<String, String> op, String why, CompletableFuture<String> done) {
        if (shuttingDown) {
            finishLifecycle(op, "cancelled: launcher is shutting down", done);
            return;
        }
        busy = false;
        op.put("stage", "stopping");
        if ("restart".equals(op.get("operation"))) {
            doRestart();
        } else {
            doStop(why);
        }
        finishLifecycle(op, "ok", done);
    }

    private void finishLifecycle(Map<String, String> op, String status, CompletableFuture<String> done) {
        Map<String, String> result = new LinkedHashMap<>();
        synchronized (op) {
            result.putAll(op);
        }
        result.put("status", status);
        result.put("finishedAt", Instant.now().toString());
        lastLifecycleResult = result;
        lifecycleOperation = null;
        busy = false;
        cancelRequested = false;
        if (!"ok".equals(status)) Log.warn(cfg.id(), op.get("operation") + " rejected: " + status);
        done.complete(status);
    }

    /** 루프 — 멈추고, 데이터를 백업하고, 설치하고, 포인터를 바꾸고, 시험한다. */
    private void switchOver(Release rel, Map<String, String> j, Path stagedJar) {
        if (shuttingDown) {
            busy = false;          // 단계 prepared 로 남는다 — 다음 기동에 버려진다
            return;
        }
        setState(AppState.UPDATING, "updating to " + rel.version());
        stage(j, "stopping");
        if (proc != null) {
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
            writeState();
        }
        stage(j, "stopped");
        if (cfg.backup().enabled()) {
            try {
                Instant t0 = Instant.now();
                Path b = DataBackup.create(cfg.backup().paths(), cfg.backup().dir(), j.get("id"));
                j.put("backup", b.toString());
                Log.info(cfg.id(), "backed up " + cfg.backup().paths().size() + " path(s) to " + b + " in "
                        + Duration.between(t0, Instant.now()).toMillis() + " ms");
            } catch (IOException | RuntimeException e) {
                finishRejected(j, "backup-failed: " + e.getMessage(), true);
                return;
            }
        } else {
            j.put("backup", "none");
        }
        stage(j, "backed-up");
        String v = rel.version().toString();
        try {
            layout.install(v, stagedJar, false);
        } catch (IOException e) {
            finishRejected(j, "install-failed: " + e.getMessage(), true);
            return;
        }
        stage(j, "installed");
        try {
            layout.setCurrent(v);                 // 이 순간부터 새 버전
        } catch (IOException e) {
            finishRejected(j, "switch-failed: " + e.getMessage(), true);
            return;
        }
        stage(j, "switched");
        trial(j, false);
    }

    /** 새 버전을 띄워 {@code health.startup-timeout} 안에 200 이 나오는지 본다. {@code reuse} 면 다시 붙은 프로세스를 그대로 시험한다. */
    private void trial(Map<String, String> j, boolean reuse) {
        busy = true;
        setState(AppState.UPDATING, "trial of " + j.get("version"));
        stage(j, "trial");
        try {
            if (!reuse || proc == null || !proc.alive()) {
                Optional<Path> jar = layout.runJar();
                if (jar.isEmpty() || !Files.isRegularFile(jar.get())) {
                    rollback(j, "jar-missing");
                    return;
                }
                startProcess(jar.get());
                writeState();
            }
        } catch (IOException e) {
            rollback(j, "cannot-start: " + e.getMessage());
            return;
        }
        Instant deadline = Instant.now().plus(cfg.health().startupTimeout());
        while (Instant.now().isBefore(deadline)) {
            if (shuttingDown) return;            // job 은 trial 로 남는다 — 다음 기동이 다시 시험한다
            if (!proc.alive()) {
                proc = null;
                rollback(j, "exited-early");
                return;
            }
            HealthChecker.Result r = HealthChecker.check(cfg.health().url(), cfg.health().timeout());
            lastHealth = r;
            if (r.ok()) {
                commit(j);
                return;
            }
            sleep(min(cfg.health().interval(), Duration.ofMillis(500)));
        }
        rollback(j, "unhealthy-timeout");
    }

    private void commit(Map<String, String> j) {
        String v = j.get("version");
        String prev = j.getOrDefault("previous", "");
        Map<String, String> hooks = new LinkedHashMap<>();
        hooks.put("pre-update", j.getOrDefault("hook.pre-update", "none"));
        if (cfg.hooks().postUpdate() != null) {
            HookRunner.Result r = HookRunner.run(cfg, "post-update", cfg.hooks().postUpdate(), vars(j), peers.inheritedEnvToDrop());
            HookRunner.log(cfg, "post-update", r);
            hooks.put("post-update", r.ok() ? "ok" : "failed");
        }
        try {
            List<String> removed = layout.prune(cfg.update().keepVersions(), Set.of(v, prev));
            if (!removed.isEmpty()) Log.info(cfg.id(), "removed old versions " + removed);
        } catch (IOException e) {
            Log.warn(cfg.id(), "could not prune old versions: " + e.getMessage());
        }
        pruneBackups(j);
        writeResult("ok", v, prev, "", hooks, backupFields(j, "none"));
        deleteJob();
        busy = false;
        crashes.clear();
        Log.info(cfg.id(), "version " + v + " is healthy - update complete");
        if (!Boolean.parseBoolean(j.getOrDefault("wasRunning", "true"))) {
            ProcessControl.stop(cfg, proc, runningToken);
            proc = null;
            setState(AppState.STOPPED, "updated to " + v + " (left stopped, as before)");
        } else {
            becomeRunning();
        }
        writeState();
    }

    /** DESIGN §7.5 — 새 버전을 멈추고, 데이터를 되돌리고, 포인터를 되돌리고, 이전 버전을 띄운다. */
    private void rollback(Map<String, String> j, String why) {
        busy = true;
        String v = j.get("version");
        String prev = j.getOrDefault("previous", "");
        Log.warn(cfg.id(), "version " + v + " did not become healthy (" + why + ") - rolling back");
        setState(AppState.UPDATING, "rolling back " + v);
        j.put("rollbackReason", why);
        stage(j, "rolling-back");
        if (proc != null) {
            ProcessControl.kill(proc);
            proc = null;
            writeState();
        }
        String restore = "none";
        String backup = j.getOrDefault("backup", "none");
        if (!backup.equals("none") && !backup.isBlank()) {
            try {
                // 작업 기록의 백업 위치도 확인한다 — 이 앱의 backup.dir 바로 아래 폴더만 복원에 쓴다
                Path b = Path.of(backup).toAbsolutePath().normalize();
                Path root = cfg.backup().dir().toAbsolutePath().normalize();
                if (!root.equals(b.getParent())) throw new IOException(backup + " is not a backup under backup.dir " + root);
                DataBackup.restore(b, cfg.backup().paths());
                restore = "ok";
                Log.info(cfg.id(), "data restored from " + backup + " (the new version's data is kept under rejected/)");
            } catch (IOException | RuntimeException e) {
                restore = "failed";
                Log.error(cfg.id(), "could not restore the data from " + backup + ": " + e.getMessage());
            }
        }
        Map<String, String> hooks = new LinkedHashMap<>();
        hooks.put("pre-update", j.getOrDefault("hook.pre-update", "none"));
        boolean canGoBack = Version.isSafeFolderName(prev) && Files.isRegularFile(layout.jarOf(prev));
        if (canGoBack) {
            try {
                layout.setCurrent(prev);
            } catch (IOException e) {
                canGoBack = false;
            }
        }
        if (restore.equals("failed")) {
            writeResult("rolled-back", v, prev, why, hooks, backupFields(j, restore));
            deleteJob();
            busy = false;
            setState(AppState.FAILED, "restore-failed: update to " + v + " failed (" + why + ") and its data could not be restored from "
                    + backup + " - fix the data, then start");
            writeState();
            return;
        }
        if (cfg.hooks().rollback() != null) {
            HookRunner.Result r = HookRunner.run(cfg, "rollback", cfg.hooks().rollback(), vars(j), peers.inheritedEnvToDrop());
            HookRunner.log(cfg, "rollback", r);
            hooks.put("rollback", r.ok() ? "ok" : "failed");
        }
        writeResult("rolled-back", v, prev, why, hooks, backupFields(j, restore));
        deleteJob();
        busy = false;
        if (!canGoBack) {
            setState(AppState.FAILED, "no-previous-version: update to " + v + " failed (" + why + ") and there is no previous version to run");
            writeState();
            return;
        }
        setState(AppState.STOPPED, "rolled back to " + prev);
        if (Boolean.parseBoolean(j.getOrDefault("wasRunning", "true"))) proceedStart();
        writeState();
    }

    /** 바꾼 것이 없거나(앱은 그대로 돈다) 설치 단계에서 실패했다. {@code afterStop} 이면 이전 버전을 다시 띄운다. 이 업데이트의 백업은 지운다. */
    private void finishRejected(Map<String, String> j, String why, boolean afterStop) {
        String v = j.getOrDefault("version", "?");
        Log.warn(cfg.id(), "update to " + v + " rejected: " + why + " (still on " + j.getOrDefault("previous", "?") + ")");
        if (j.containsKey("id")) DataBackup.deletePartial(cfg.backup().dir(), j.get("id"));
        String b = j.getOrDefault("backup", "none");
        if (!b.equals("none") && !b.isBlank()) AppLayout.deleteTree(Path.of(b));
        writeResult("rejected", v, j.getOrDefault("previous", ""), why, Map.of(), Map.of("backup", "none", "restore", "none"));
        deleteJob();
        AppLayout.deleteTree(layout.stagingDir());
        busy = false;
        cancelRequested = false;
        if (afterStop) {
            setState(AppState.STOPPED, "update rejected: " + why);
            if (Boolean.parseBoolean(j.getOrDefault("wasRunning", "true"))) proceedStart();
            writeState();
        }
    }

    private void pruneBackups(Map<String, String> j) {
        if (!cfg.backup().enabled()) return;
        String b = j.getOrDefault("backup", "none");
        Set<Path> protect = b.equals("none") || b.isBlank() ? Set.of() : Set.of(Path.of(b));
        try {
            List<String> removed = DataBackup.prune(cfg.backup().dir(), cfg.backup().keep(), protect);
            if (!removed.isEmpty()) Log.info(cfg.id(), "removed old data backups " + removed);
        } catch (IOException e) {
            Log.warn(cfg.id(), "could not prune data backups: " + e.getMessage());
        }
    }

    private static Map<String, String> backupFields(Map<String, String> j, String restore) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("backup", j.getOrDefault("backup", "none"));
        if (restore != null) m.put("restore", restore);
        return m;
    }

    private Map<String, String> vars(Map<String, String> j) {
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("id", cfg.id());
        vars.put("home", layout.home().toString().replace('\\', '/'));
        vars.put("version", j.getOrDefault("version", ""));
        vars.put("from-version", j.getOrDefault("previous", ""));
        String b = j.getOrDefault("backup", "none");
        vars.put("backup-dir", b.equals("none") ? "" : b);
        return vars;
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }

    // ═════════════════════════ 기록 ═════════════════════════

    private void setState(AppState next, String why) {
        AppState prev = state;
        state = next;
        reason = why;
        phaseSince = Instant.now();
        if (prev != next) {
            Log.info(cfg.id(), prev.lower() + " -> " + next.lower() + (why == null || why.isEmpty() ? "" : " (" + why + ")"));
            peers.stateChanged(cfg.id(), prev, next);
        }
    }

    private void stage(Map<String, String> j, String stage) {
        j.put("stage", stage);
        writeJob();
    }

    private synchronized void writeJob() {
        Map<String, String> j = job;
        if (j == null) return;
        Map<String, String> copy;
        synchronized (j) {
            copy = new LinkedHashMap<>(j);
        }
        try {
            ConfFile.write(layout.jobFile(), copy);
        } catch (IOException e) {
            Log.warn(cfg.id(), "cannot write the update job: " + e.getMessage());
        }
    }

    private synchronized void deleteJob() {
        job = null;
        try {
            Files.deleteIfExists(layout.jobFile());
        } catch (IOException e) {
            Log.warn(cfg.id(), "cannot delete the update job: " + e.getMessage());
        }
    }

    private void writeResult(String status, String version, String from, String why, Map<String, String> hooks,
                             Map<String, String> extra) {
        Map<String, String> r = new LinkedHashMap<>();
        r.put("status", status);
        r.put("version", version);
        r.put("from", from);
        r.put("reason", why);
        r.put("at", Instant.now().toString());
        r.putAll(extra);
        hooks.forEach((k, v) -> r.put("hook." + k, v));
        lastResult = r;
        try {
            ConfFile.write(layout.resultFile(), r);
        } catch (IOException e) {
            Log.warn(cfg.id(), "cannot write the update result: " + e.getMessage());
        }
    }

    private void writeState() {
        Map<String, String> s = new LinkedHashMap<>();
        AppProcess p = proc;
        s.put("pid", p == null ? "" : String.valueOf(p.pid()));
        s.put("startInstant", p == null ? "" : p.startInstant().toString());
        s.put("log", p == null || p.logFile() == null ? "" : p.logFile().toString());
        s.put("desired", desiredStopped ? "stopped" : "running");
        s.put("state", state.lower());
        if (p != null) launchHashes.forEach((k, v) -> s.put(LaunchHashes.PREFIX + k, v));
        try {
            s.put("version", displayVersion());
            layout.writeState(s);
        } catch (IOException e) {
            Log.warn(cfg.id(), "cannot write state: " + e.getMessage());
        }
    }

    // ═════════════════════════ 스냅샷 ═════════════════════════

    /** API 용 상태 — 어느 스레드에서나. */
    Map<String, Object> status(boolean detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", cfg.id());
        m.put("state", state.lower());
        m.put("reason", reason);
        m.put("since", phaseSince.toString());
        AppProcess p = proc;
        m.put("pid", p == null ? null : p.pid());
        String version;
        try {
            version = displayVersion();
        } catch (IOException e) {
            version = "unknown";
        }
        m.put("version", version);
        m.put("enabled", cfg.enabled());
        m.put("origin", cfg.registration().origin().name().toLowerCase());
        m.put("approved", cfg.registration().approved());
        m.put("remoteHost", cfg.registration().remoteHost());
        HealthChecker.Result h = lastHealth;
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("url", cfg.health().url() == null ? null : cfg.health().url().toString());
        health.put("lastAt", h == null ? null : h.at().toString());
        health.put("lastOk", h == null ? null : h.ok());
        health.put("lastMillis", h == null ? null : h.millis());
        health.put("lastError", h == null ? null : h.error());
        health.put("consecutiveFailures", consecutiveFailures);
        m.put("health", health);
        m.put("dependsOn", cfg.deps().dependsOn());
        m.put("waitingFor", state == AppState.WAITING ? waitingFor : List.of());
        m.put("updateSource", cfg.update().source().name().toLowerCase());
        m.put("updateAvailable", cfg.updatable() && available());
        Release lr = latest;
        m.put("latestVersion", cfg.updatable() && lr != null ? lr.version().toString() : null);
        m.put("updating", busy && lifecycleOperation == null);
        Map<String, String> op = lifecycleOperation;
        m.put("lifecycleOperation", op == null ? null : copyMap(op));
        List<String> rn = restartNeeded();
        m.put("restartNeeded", detail ? rn : (Object) !rn.isEmpty());
        if (detail) {
            m.put("home", layout.home().toString());
            m.put("crashesInWindow", crashes.size());
            m.put("restartAt", state == AppState.RESTARTING && restartAt != null ? restartAt.toString() : null);
            m.put("logFile", logFilePath());
            m.put("lastLifecycle", lastLifecycle);
            m.put("lastAliveAt", lastAliveAt == null ? null : lastAliveAt.toString());
            m.put("lastLifecycleResult", lastLifecycleResult.isEmpty() ? null : lastLifecycleResult);
            m.put("update", updateStatus(false, false));
        }
        return m;
    }

    private static Map<String, String> copyMap(Map<String, String> source) {
        synchronized (source) {
            return new LinkedHashMap<>(source);
        }
    }

    /** 앱용 API 의 {@code GET /apps/{id}/update} 본문 — DESIGN §9.3. */
    Map<String, Object> updateStatus(boolean canCheck, boolean canApply) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("appId", cfg.id());
        m.put("source", cfg.update().source().name().toLowerCase());
        String cur = cfg.updatable() ? currentVersionText() : null;
        if (!cfg.updatable()) {
            try {
                cur = displayVersion();
            } catch (IOException e) {
                cur = "unknown";
            }
        }
        m.put("current", cur);
        Release r = latest;
        m.put("latest", r == null ? null : r.version().toString());
        m.put("available", cfg.updatable() && available());
        m.put("notes", r == null ? null : r.notes());
        m.put("checkedAt", checkedAt == null ? null : checkedAt.toString());
        m.put("checkError", checkError);
        Map<String, String> j = job;
        if (j == null) {
            m.put("job", null);
        } else {
            Map<String, Object> jm = new LinkedHashMap<>();
            synchronized (j) {
                jm.put("version", j.getOrDefault("version", ""));
                jm.put("stage", j.getOrDefault("stage", ""));
                if ("waiting-stop".equals(j.get("stage"))) {
                    jm.put("waitingSince", j.get("waitingSince"));
                    jm.put("waitReason", j.getOrDefault("waitReason", ""));
                    jm.put("waitDeadline", j.get("waitDeadline"));
                }
            }
            m.put("job", jm);
        }
        m.put("lastResult", lastResult.isEmpty() ? null : lastResult);
        Map<String, String> op = lifecycleOperation;
        m.put("lifecycleOperation", op == null ? null : copyMap(op));
        m.put("lastLifecycleResult", lastLifecycleResult.isEmpty() ? null : lastLifecycleResult);
        m.put("canCheck", canCheck);
        m.put("canApply", canApply);
        return m;
    }

    /** 지금 프로세스의 출력 파일, 없으면 가장 최근 것 — 로그 API 가 상태 전체를 만들지 않고 부른다. 없으면 null. */
    String logFilePath() {
        AppProcess p = proc;
        return p == null || p.logFile() == null ? latestLogFile() : p.logFile().toString();
    }

    private String latestLogFile() {
        try (Stream<Path> files = Files.list(layout.logsDir())) {
            return files.filter(f -> f.getFileName().toString().startsWith("stdout-")).max(Path::compareTo)
                    .map(Path::toString).orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 표시용 버전 — 원격 앱은 알려 준 값, 아니면 jar 나 포인터에서. */
    private String displayVersion() throws IOException {
        if (cfg.remote()) return reportedVersion.isEmpty() ? "unknown" : reportedVersion;
        return layout.runVersion();
    }

    // ═════════════════════════ 자동 등록 (DESIGN §9.6) ═════════════════════════

    /**
     * 등록·다시 알림 — 요청한 앱에 붙고 감시를 (다시) 시작한다. 같은 PC 의 앱이면 그 pid 에, 원격 앱이면 새 감시 회차로. 새 토큰을 이 프로세스와
     * 말할 토큰으로 쓴다(앱은 응답으로 받는다). 루프에서.
     *
     * @return 붙었으면 null, 아니면 사유
     */
    String announce(long pid, String version, String token) {
        if (busy) return "updating";
        if (cfg.remote()) {
            appToken = token;
            runningToken = token;
            reportedVersion = version == null ? "" : version;
            desiredStopped = false;
            watchRemote("the app announced itself" + (reportedVersion.isEmpty() ? "" : " (version " + reportedVersion + ")"));
            writeState();
            return null;
        }
        if (proc != null && proc.alive()) return "already running (pid " + proc.pid() + ")";
        Optional<AppProcess> p = ProcessControl.adoptPid(pid);
        if (p.isEmpty()) return "process " + pid + " is not running (or its start time cannot be read)";
        appToken = token;
        runningToken = token;
        proc = p.get();
        launchHashes = Map.of();     // 런처가 띄우지 않았다 — 무엇으로 떴는지 모른다
        desiredStopped = false;
        crashes.clear();
        restartAt = null;
        startedAt = Instant.now();
        nextHealthAt = Instant.now();
        consecutiveFailures = 0;
        setState(AppState.STARTING, "the app announced itself (pid " + pid + ")");
        writeState();
        return null;
    }

    /** 승인 — 설정의 {@code approved} 만 바꾼다(파일은 AppManager 가 쓴다). 루프에서. */
    void approve(AppConfig approved) {
        this.cfg = approved;
        if (state == AppState.OFFLINE && reason.startsWith("not approved")) reason = "approved - start it or wait for the app to announce itself";
    }

    // ═════════════════════════ 설정 API (DESIGN §9.7) ═════════════════════════

    /**
     * 설정을 바꿔 끼운다(파일은 AppManager 가 쓴다). 반영 시점은 키마다 다르다 — 상태 확인·재시작·선후 관계 규칙은 루프가 늘 {@link #cfg} 를 읽으므로
     * 바로, 실행 키는 다음 시작부터, 정지 확인·백업·hook 은 다음 업데이트부터. 업데이트 소스가 바뀌면 마지막 확인 결과를 지우고 다시 확인하고,
     * 확인 주기가 바뀌면 다음 확인 시각을 다시 센다. 루프에서.
     *
     * @return 바꿨으면 null, 아니면 사유(업데이트 중)
     */
    String reconfigure(AppConfig next) {
        if (busy) return "updating";
        AppConfig prev = cfg;
        cfg = next;
        if (!prev.run().jarName().equals(next.run().jarName()) || !java.util.Objects.equals(prev.run().jarPath(), next.run().jarPath())) {
            layout = new AppLayout(next);
        }
        boolean sourceChanged = !sameSource(prev.update(), next.update());
        if (sourceChanged) {
            sourceGeneration++;
            latest = null;
            checkError = null;
            checkedAt = null;
        }
        if (!next.updatable()) {
            nextCheckAt = null;
        } else if (sourceChanged) {
            nextCheckAt = Instant.now();                 // 다음 틱에 새 소스로 확인한다(진행 중인 확인이 있으면 그것이 다시 확인한다)
        } else if (!prev.update().check().equals(next.update().check())) {
            scheduleNextCheck();
        }
        return null;
    }

    /** 확인 결과를 바꾸는 업데이트 소스 설정이 같은가 — 주기·적용 방식·보관 개수·크기 한도는 결과와 관계없다. */
    private static boolean sameSource(AppConfig.Update a, AppConfig.Update b) {
        return a.source() == b.source() && a.githubRepo().equals(b.githubRepo()) && a.githubAsset().equals(b.githubAsset())
                && a.githubTokenEnv().equals(b.githubTokenEnv()) && java.util.Objects.equals(a.githubApiBase(), b.githubApiBase())
                && a.githubDownloadHosts().equals(b.githubDownloadHosts()) && java.util.Objects.equals(a.folder(), b.folder())
                && a.folderAsset().equals(b.folderAsset()) && a.verifyBuildInfo() == b.verifyBuildInfo()
                && java.util.Objects.equals(a.signatureKey(), b.signatureKey());
    }

    /**
     * 돌고 있는 프로세스가 지금 설정과 다른 실행 설정으로 떴으면 그 키들 — 멈춰 있거나, 원격 앱이거나, 런처가 띄우지 않은 프로세스면 빈 목록.
     * 어느 스레드에서나.
     */
    List<String> restartNeeded() {
        return restartNeeded(cfg, layout);
    }

    /** 설정을 {@code c} 로 바꾸면 재시작이 필요할 키들 — 설정 API 의 {@code dryRun}. */
    List<String> restartNeededWith(AppConfig c) {
        return restartNeeded(c, new AppLayout(c));
    }

    private List<String> restartNeeded(AppConfig c, AppLayout l) {
        AppProcess p = proc;
        Map<String, String> launched = launchHashes;
        if (c.remote() || p == null || !p.alive() || launched.isEmpty()) return List.of();
        try {
            return LaunchHashes.differ(launched, LaunchHashes.of(c, l.runJar().orElse(null)));
        } catch (IOException e) {
            return List.of();
        }
    }

    // ═════════════════════════ 작은 도우미 ═════════════════════════

    private static long parseLong(String s) {
        try {
            return s == null || s.isBlank() ? 0 : Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(Math.max(10, d.toMillis()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
