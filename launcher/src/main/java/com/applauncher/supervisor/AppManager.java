package com.applauncher.supervisor;

import com.applauncher.app.AppLayout;
import com.applauncher.config.AppConfig;
import com.applauncher.config.AppSet;
import com.applauncher.config.LauncherSettings;
import com.applauncher.process.ProcessControl;
import com.applauncher.update.Release;
import com.applauncher.util.Log;
import com.applauncher.util.Tokens;
import com.applauncher.util.Version;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 등록된 앱 전체를 다룬다 — supervisor 들, 잠금, 앱 토큰, 그리고 앱 사이의 규칙(선후 관계, DESIGN §5.6). 관리 API 와 CLI 가 이 클래스를 통한다.
 */
public final class AppManager implements Peers {

    static final Duration CHECK_GAP = Duration.ofSeconds(10);
    /** 앱이 요청한 재시작 사이의 최소 간격 — 기동할 때마다 재시작을 요청하는 앱이 끝없이 돌지 않게. */
    static final Duration APP_RESTART_GAP = Duration.ofSeconds(30);
    /** 앱이 요청한 재시작은 202 를 돌려준 뒤 이만큼 기다렸다 시작한다. */
    static final Duration APP_RESTART_DELAY = Duration.ofSeconds(5);

    private final LauncherSettings settings;
    /** 앱 묶음과 supervisor 들 — 자동 등록이 실행 중에 앱을 더하므로 통째로 바꿔 끼운다(읽는 쪽은 받은 사본을 그대로 쓴다). */
    private volatile AppSet set;
    private volatile Map<String, Supervisor> sups = new LinkedHashMap<>();
    private final Object addLock = new Object();
    private final Registrar registrar;
    private final ConfigEditor configEditor;
    private final List<FileLock> locks = new ArrayList<>();
    private final List<FileChannel> channels = new ArrayList<>();
    private final Map<String, String> appTokens = new ConcurrentHashMap<>();   // API 스레드가 읽고 rotate 가 쓴다
    private final Map<String, Instant> lastAppRestart = new LinkedHashMap<>();
    private volatile String apiUrl;
    /**
     * 모든 앱의 {@code update.github.token-env} — 런처는 이 이름의 변수로 GitHub 를 부르지만, 어느 앱 · hook 에도 물려주지 않는다. 설정 API 가
     * 이름을 바꿔도 옛 이름은 남긴다(한 번 토큰 이름이었던 변수는 계속 막는다).
     */
    private volatile Set<String> inheritedEnvToDrop;

    public AppManager(LauncherSettings settings, AppSet set) {
        this.settings = settings;
        this.set = set;
        this.inheritedEnvToDrop = Set.copyOf(set.apps().values().stream().map(c -> c.update().githubTokenEnv())
                .filter(n -> n != null && !n.isBlank()).toList());
        this.registrar = new Registrar(this, settings);
        this.configEditor = new ConfigEditor(this, settings);
    }

    // ═════════════════════════ 기동 · 종료 ═════════════════════════

    /** 앱마다 잠금을 잡고 토큰을 준비하고 supervisor 를 만든다. 잠금을 못 잡은 앱은 FAILED 로만 남는다. */
    public void open() {
        for (AppConfig cfg : set.apps().values()) {
            sups.put(cfg.id(), prepare(cfg));
            configEditor.remember(cfg.id());
        }
        set.errors().forEach((id, why) -> Log.error(id, "not registered - " + why));
        set.warnings().forEach((id, ws) -> ws.forEach(w -> Log.warn(id, w)));
    }

    /** 잠금 · 앱 토큰 · supervisor — 기동 때와 자동 등록 때. */
    private Supervisor prepare(AppConfig cfg) {
        {
            AppLayout layout = new AppLayout(cfg);
            String token = null;
            String lockProblem = null;
            try {
                Files.createDirectories(layout.metaDir());
                // 잠금을 먼저 잡는다 — 다른 런처가 관리하는 앱의 토큰 파일은 만들지도 권한을 바꾸지도 않는다
                FileChannel ch = FileChannel.open(layout.lockFile(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock;
                try {
                    lock = ch.tryLock();
                } catch (OverlappingFileLockException e) {
                    lock = null;
                }
                if (lock == null) {
                    ch.close();
                    lockProblem = "locked-by-other-launcher: another launcher manages " + cfg.home();
                } else {
                    channels.add(ch);
                    locks.add(lock);
                    token = Tokens.readOrCreate(layout.appTokenFile());
                }
            } catch (IOException e) {
                lockProblem = "cannot prepare " + layout.metaDir() + ": " + e.getMessage();
            }
            Supervisor s = new Supervisor(cfg, this, settings.tick(), settings.timeZone(), token);
            if (lockProblem != null) {
                s.markLocked(lockProblem);
                Log.error(cfg.id(), lockProblem);
            }
            if (token != null) appTokens.put(cfg.id(), token);
            return s;
        }
    }

    // ═════════════════════════ 자동 등록 (DESIGN §9.6) ═════════════════════════

    /** {@code POST /register} — 판정과 파일 만들기는 {@link Registrar}. */
    public OpResult register(Map<String, Object> body, java.net.InetAddress from, String apiUrlSeen) {
        return registrar.register(body, from, apiUrlSeen);
    }

    /** 설정 파일을 만든 새 앱을 실행 중에 더한다 — 잠금·토큰·supervisor 를 만들고 루프를 시작한다. */
    Supervisor addRegistered(AppConfig cfg, List<String> warnings) {
        synchronized (addLock) {
            Supervisor s = prepare(cfg);
            Map<String, Supervisor> next = new LinkedHashMap<>(sups);
            next.put(cfg.id(), s);
            set = set.plus(cfg, warnings);
            sups = next;
            warnings.forEach(w -> Log.warn(cfg.id(), w));
            configEditor.remember(cfg.id());
            s.startLoop();
            return s;
        }
    }

    // ═════════════════════════ 설정 API (DESIGN §9.7) ═════════════════════════

    /** {@code GET /apps/{id}/config}. */
    public OpResult configView(String id) {
        return configEditor.view(id);
    }

    /** {@code PUT /apps/{id}/config} — 자동 등록·승인과 같은 잠금으로 한 줄로 세운다. */
    public OpResult updateConfig(String id, String ifMatch, Map<String, Object> body, boolean dryRun, String actor) {
        synchronized (addLock) {
            return configEditor.update(id, ifMatch, body, dryRun, actor);
        }
    }

    AppSet appSet() {
        return set;
    }

    /**
     * 설정 API 가 검증한 새 묶음으로 바꿔 끼운다 — supervisor 순서도 새 시작 순서로. {@code added} 가 있으면(설정 오류였던 앱) 잠금·토큰·
     * supervisor 를 만들고 루프를 시작한다(띄우지는 않는다). {@link #addLock} 을 쥔 요청이 부른다 — 앱의 루프 안에서 불리기도 하므로 여기서 잠그지 않는다.
     */
    void swapSet(AppSet next, AppConfig added) {
        Map<String, Supervisor> cur = sups;
        Supervisor fresh = added == null ? null : prepare(added);
        Map<String, Supervisor> ordered = new LinkedHashMap<>();
        for (String id : next.apps().keySet()) {
            Supervisor x = fresh != null && id.equals(added.id()) ? fresh : cur.get(id);
            if (x != null) ordered.put(id, x);
        }
        cur.forEach(ordered::putIfAbsent);
        Set<String> drop = new java.util.HashSet<>(inheritedEnvToDrop);
        next.apps().values().forEach(c -> {
            String n = c.update().githubTokenEnv();
            if (n != null && !n.isBlank()) drop.add(n);
        });
        inheritedEnvToDrop = Set.copyOf(drop);
        set = next;
        sups = ordered;
        if (fresh != null) fresh.startLoop();
    }

    Supervisor supervisor(String id) {
        return sups.get(id);
    }

    Iterable<Supervisor> supervisors() {
        return sups.values();
    }

    boolean hasConfigError(String id) {
        return set.errors().containsKey(id);
    }

    /** 런처 설정 — {@code GET /launcher} 가 보인다. */
    public LauncherSettings settings() {
        return settings;
    }

    /**
     * 등록·다시 알림 — 앱 토큰을 새로 만들고(프로세스마다 새 토큰) 요청한 프로세스(원격 앱이면 새 감시 회차)에 붙는다.
     *
     * @return 새 토큰, 붙지 못했으면 {@link IllegalStateException}(사유)
     */
    String announce(Supervisor s, long pid, String version) throws IOException {
        String token = Tokens.create(s.layout.appTokenFile());
        String bad;
        try {
            bad = s.call(() -> s.announce(pid, version, token)).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            bad = e.toString();
        }
        // 실패해도 파일은 이미 새 값이다 — 비교 값도 맞춘다(다음 기동에 그 값을 넘긴다)
        appTokens.put(s.cfg.id(), token);
        if (bad == null) return token;
        s.rotateAppToken(token);
        throw new IllegalStateException(bad);
    }

    /** {@code GET /apps/{id}/approve} — 무엇을 승인하는지(DESIGN §9.6): 실행할 jar 와 명령, 다른 사용자가 바꿀 수 있는지. */
    public OpResult approvalInfo(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        AppConfig c = s.cfg;
        if (c.remote()) return OpResult.error(409, "remote-app", id + " runs on another PC - there is nothing to approve");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("approved", c.registration().approved());
        m.put("home", c.home().toString());
        List<String> warnings = new ArrayList<>();
        try {
            Optional<java.nio.file.Path> jar = s.layout.runJar();
            m.put("jar", jar.map(Object::toString).orElse(null));
            if (jar.isPresent() && Files.isRegularFile(jar.get())) {
                m.put("jarBytes", Files.size(jar.get()));
                m.put("jarSha256", com.applauncher.util.Jars.sha256(jar.get()));
                m.put("jarOwner", Files.getOwner(jar.get()).getName());
                List<String> who = com.applauncher.util.FilePermissions.othersWhoCanWrite(jar.get());
                if (!who.isEmpty()) warnings.add(jar.get() + " can be changed by " + String.join(", ", who));
            }
        } catch (IOException e) {
            warnings.add("cannot read the jar: " + e.getMessage());
        }
        List<String> homeWho = com.applauncher.util.FilePermissions.othersWhoCanWrite(c.home());
        if (!homeWho.isEmpty()) warnings.add(c.home() + " can be changed by " + String.join(", ", homeWho));
        m.put("javaBin", c.run().javaBin() == null ? "(the launcher's java)" : c.run().javaBin().toString());
        m.put("javaOpts", c.run().javaOpts());
        m.put("args", c.run().args());
        m.put("warnings", warnings);
        return OpResult.ok("approving lets the launcher start this jar as its own service account").with("app", m);
    }

    /**
     * 승인 — 앱 설정의 {@code approved} 한 줄을 {@code true} 로 바꿔 쓰고(임시 파일 → 원자적 이동) 바로 반영한다. 다른 줄은 건드리지 않는다.
     */
    public OpResult approve(String id) {
        synchronized (addLock) {      // 설정 API 와 같은 파일을 쓴다 — 한 줄로 세운다
            return approveLocked(id);
        }
    }

    private OpResult approveLocked(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (s.cfg.remote()) return OpResult.error(409, "remote-app", id + " runs on another PC - there is nothing to approve");
        if (s.cfg.registration().approved()) return OpResult.ok(id + " is already approved");
        java.nio.file.Path file = settings.appsDir().resolve(id + ".properties");
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8));
            boolean found = false;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).strip().matches("approved\\s*=.*")) {
                    lines.set(i, "approved=true");
                    found = true;
                }
            }
            if (!found) lines.add("approved=true");
            // 등록 때 적은 "승인 전" 안내 주석은 이제 틀린 말이다
            lines.removeIf(l -> l.startsWith("# not approved yet"));
            java.nio.file.Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, String.join("\n", lines) + "\n", java.nio.charset.StandardCharsets.UTF_8);
            com.applauncher.util.ConfFile.moveReplacing(tmp, file);
            configEditor.remember(id);
        } catch (IOException e) {
            return OpResult.error(500, "io", "cannot update " + file + ": " + e.getMessage());
        }
        AppConfig approved = s.cfg.withApproved(true);
        try {
            s.call(() -> {
                s.approve(approved);
                return null;
            }).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            return OpResult.error(500, "internal", "approved in the file but not applied: " + e);
        }
        Log.info(id, "approved - the launcher may start it from now on");
        return OpResult.ok("approved " + id + " - the launcher may now start, restart and update it");
    }

    public void setApiUrl(String url) {
        this.apiUrl = url;
    }

    /** 루프 시작(복구·다시 붙기 포함) 후, 설정대로 자동 시작한다. */
    public void startAll(boolean onLauncherStart) {
        sups.values().forEach(Supervisor::startLoop);
        if (!onLauncherStart) return;
        for (Supervisor s : sups.values()) {
            AppConfig c = s.cfg;
            if (c.enabled() && c.launchable() && c.run().startOnLauncherStart() && !s.desiredStopped() && !s.locked()
                    && (s.state() == AppState.STOPPED || s.state() == AppState.OFFLINE)) {
                start(c.id(), false);
            }
        }
    }

    /** 런처 종료 — {@code stopApps} 면 기대는 앱부터 역순으로 멈춘다. */
    public void shutdown(boolean stopApps) {
        if (stopApps) stopAllAndWait(Duration.ofMinutes(5), true);
        List<Supervisor> reverse = new ArrayList<>(sups.values());
        java.util.Collections.reverse(reverse);
        for (Supervisor s : reverse) s.shutdown(stopApps, Duration.ofSeconds(60));   // 대기열에 남은 시작이 있었으면 여기서 멈춘다
        for (FileLock l : locks) {
            try {
                l.release();
            } catch (IOException ignored) {
                // 프로세스가 끝나면 풀린다
            }
        }
        for (FileChannel c : channels) {
            try {
                c.close();
            } catch (IOException ignored) {
                // 위와 같다
            }
        }
    }

    // ═════════════════════════ 수명주기 동작 ═════════════════════════

    public OpResult start(String id) {
        return start(id, true);
    }

    /**
     * @param probe 띄우기 전 점유 확인을 여기서도 해서 409 로 바로 알릴지 — 관리 요청이면 true. 런처 기동의 자동 시작은 false(앱마다 supervisor 가
     *              자기 루프에서 확인한다 — 앱이 많아도 기동이 그만큼 늦어지지 않게)
     */
    private OpResult start(String id, boolean probe) {
        OpResult bad = check(id);
        if (bad != null) return bad;
        Supervisor s = sups.get(id);
        if (!s.cfg.enabled()) return OpResult.error(409, "disabled", id + " is disabled (enabled=false)");
        if (!s.cfg.launchable()) {
            // 원격 앱 · 승인 전 앱은 새로 띄울 수 없다 — OFFLINE 에서 감시를 다시 시작하는 것만 된다(DESIGN §9.6)
            boolean resume = s.state() == AppState.OFFLINE && (s.cfg.remote() || s.hasProcess());
            if (!resume) return notLaunchable(s);
            s.submit(s::doStart);
            return OpResult.accepted("monitoring " + id + " again");
        }
        if (probe && !s.state().active() && !s.hasProcess() && Supervisor.alreadyAnswering(s.cfg)) {
            // 런처 밖에서 이미 돈다(DESIGN §9.8.2) — 연동 라이브러리를 넣은 앱이면 등록 요청으로 붙는다
            return OpResult.error(409, "already-answering", id + " already answers on " + s.cfg.health().url()
                    + " - it runs outside the launcher; stop that process first (an app with the integration library joins by itself)");
        }
        List<String> alsoStarted = new ArrayList<>();
        for (String d : set.allDependencies(id)) {
            Supervisor ds = sups.get(d);
            if (ds.locked() || !ds.cfg.enabled() || !ds.cfg.launchable()) continue;
            AppState st = ds.state();
            if (st == AppState.STOPPED || st == AppState.RESTARTING) {
                ds.submit(ds::doStart);
                alsoStarted.add(d);
            }
        }
        s.submit(s::doStart);
        return OpResult.accepted("starting " + id).with("alsoStarting", alsoStarted);
    }

    public OpResult stop(String id, boolean cascade, boolean force) {
        OpResult bad = check(id);
        if (bad != null) return bad;
        Supervisor rs = sups.get(id);
        if (rs.cfg.remote()) {
            // 원격 앱 — 정상 종료 요청만, 결과를 바로 돌려준다(강제 종료 수단이 없다)
            try {
                String why = rs.call(rs::doStopRemote).get(ProcessControl.SHUTDOWN_REQUEST_LIMIT.plusSeconds(10).toMillis(), TimeUnit.MILLISECONDS);
                if (why != null) return OpResult.error(502, "shutdown-failed", id + ": " + why);
                return OpResult.ok("asked " + id + " on " + rs.cfg.registration().remoteHost() + " to shut down");
            } catch (Exception e) {
                return OpResult.error(502, "shutdown-failed", id + ": " + e);
            }
        }
        List<String> running = set.allDependents(id).stream().filter(d -> !sups.get(d).locked() && sups.get(d).state().active()).toList();
        if (!running.isEmpty() && !cascade) {
            return OpResult.error(409, "has-running-dependents", id + " is required by running apps " + running
                    + " - stop them first or use cascade").with("dependents", running);
        }
        for (String d : running) {
            if (sups.get(d).busy() && !force) return OpResult.error(409, "busy", d + " has an operation in progress");
        }
        List<String> order = new ArrayList<>(running);
        java.util.Collections.reverse(order);                   // 기대는 앱부터
        order.add(id);
        Thread.ofVirtual().name("stop-" + id).start(() -> {
            for (String a : order) awaitStop(a, "stopped by request", force, null);
        });
        return OpResult.accepted(force ? "stopping " + order + " without waiting for stop-check" : "stopping " + order)
                .with("order", order);
    }

    public OpResult restart(String id, boolean force) {
        OpResult bad = check(id);
        if (bad != null) return bad;
        Supervisor s = sups.get(id);
        if (!s.cfg.launchable()) return notLaunchable(s);
        s.submit(() -> s.startLifecycle("restart", "restarting by request", force, "admin"));
        return OpResult.accepted("restarting " + id + (force ? " without waiting for stop-check" : ""));
    }

    /**
     * 앱이 자기 재시작을 요청한다(설정 변경 적용 등) — {@code app-api.allow-restart} 는 API 가 거른다.
     * 관리자 재시작과 같은 stop-check 대기 정책을 사용한다.
     * 앱이 202 를 받고 자기 요청을 마무리할 수 있도록 {@link #APP_RESTART_DELAY} 뒤에 멈춘다. 재시작 루프를 막으려고 {@link #APP_RESTART_GAP} 간격으로 제한한다.
     */
    public OpResult restartByApp(String id) {
        OpResult bad = check(id);
        if (bad != null) return bad;
        Supervisor s = sups.get(id);
        if (!s.cfg.launchable()) return notLaunchable(s);
        synchronized (lastAppRestart) {
            Instant last = lastAppRestart.get(id);
            if (last != null && Duration.between(last, Instant.now()).compareTo(APP_RESTART_GAP) < 0) {
                return OpResult.error(429, "too-many-restarts", "wait " + APP_RESTART_GAP.toSeconds() + "s between restarts requested by the app");
            }
            lastAppRestart.put(id, Instant.now());
        }
        Log.info(id, "restart requested by the app");
        Thread.ofVirtual().name("app-restart-" + id).start(() -> {
            try {
                Thread.sleep(APP_RESTART_DELAY.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            s.submit(s::doRestartRequestedByApp);
        });
        return OpResult.accepted("restarting " + id + " (requested by the app)");
    }

    public OpResult startAllApps() {
        List<String> started = new ArrayList<>();
        for (Supervisor s : sups.values()) {
            if (!s.locked() && s.cfg.enabled() && s.cfg.launchable() && !s.busy()) {
                s.submit(s::doStart);
                started.add(s.cfg.id());
            }
        }
        return OpResult.accepted("starting all").with("apps", started);
    }

    public OpResult stopAllApps(boolean force) {
        Thread.ofVirtual().name("stop-all").start(() -> stopAllAndWait(Duration.ofMinutes(5), force));
        return OpResult.accepted("stopping all (dependents first)");
    }

    /** 기대는 앱이 모두 멈춘 앱부터 물결처럼 멈춘다 — 같은 물결 안은 동시에. */
    void stopAllAndWait(Duration limit, boolean force) {
        Instant deadline = Instant.now().plus(limit);
        while (Instant.now().isBefore(deadline)) {
            List<String> wave = new ArrayList<>();
            for (Supervisor s : sups.values()) {
                // 원격 앱은 런처가 띄운 것이 아니다 — "모두 중지" 와 런처 종료(on-shutdown=stop-apps)는 그 PC 의 앱을 건드리지 않는다
                if (s.locked() || s.cfg.remote() || !(s.state().active() || s.hasProcess())) continue;
                boolean dependentsDown = set.allDependents(s.cfg.id()).stream()
                        .noneMatch(d -> !sups.get(d).locked() && (sups.get(d).state().active() || sups.get(d).hasProcess()));
                if (dependentsDown) wave.add(s.cfg.id());
            }
            if (wave.isEmpty()) return;
            List<Thread> ts = wave.stream().map(a ->
                    Thread.ofVirtual().start(() -> awaitStop(a, "stopped (stop all)", force, deadline))).toList();
            for (Thread t : ts) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void awaitStop(String id, String why, boolean force, Instant deadline) {
        Supervisor s = sups.get(id);
        // 전체 중지는 기존 stop-check 대기를 취소한 뒤 다시 시작한다. 특히 force=true 에서 기존 재시작 대기가 영구히 막지 못하게 한다.
        if (s.busy() && (s.requestCancel() || s.requestLifecycleCancel(false))) {
            Instant until = Instant.now().plusSeconds(10);
            while (s.busy() && Instant.now().isBefore(until)) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        try {
            CompletableFuture<String> done = s.call(() -> s.startLifecycle("stop", why, force, "admin")).get(10, TimeUnit.SECONDS);
            long remainingMillis = deadline == null ? Long.MAX_VALUE : Math.max(1, Duration.between(Instant.now(), deadline).toMillis());
            String result = deadline == null ? done.get() : done.get(remainingMillis, TimeUnit.MILLISECONDS);
            if (!"ok".equals(result)) Log.warn(id, "stop was not completed: " + result);
        } catch (java.util.concurrent.TimeoutException e) {
            if (s.requestLifecycleCancel(false)) Log.warn(id, "stop-all deadline reached - cancelled the stop-check wait");
            else Log.warn(id, "stop-all deadline reached while stopping");
        } catch (Exception e) {
            Log.warn(id, "stop did not finish: " + e);
        }
    }

    /** 런처가 띄울 수 없는 앱에 시작·재시작·적용을 요청했다. */
    private static OpResult notLaunchable(Supervisor s) {
        AppConfig c = s.cfg;
        if (c.remote()) {
            return OpResult.error(409, "remote-app", c.id() + " runs on another PC (" + c.registration().remoteHost()
                    + ") - the launcher can only watch it and ask it to shut down");
        }
        return OpResult.error(409, "not-approved", c.id() + " registered itself and is not approved yet - the launcher does not start it "
                + "until an admin runs: launcher --ctl approve " + c.id());
    }

    private OpResult check(String id) {
        if (set.errors().containsKey(id)) return OpResult.error(409, "config-error", set.errors().get(id));
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (s.locked()) return OpResult.error(409, "locked", s.state().lower() + ": locked by another launcher");
        if (s.busy()) return OpResult.error(409, "busy", id + " has an operation in progress");
        return null;
    }

    // ═════════════════════════ 업데이트 동작 ═════════════════════════

    /** 즉시 확인 — 10초 간격 제한. 결과가 저장될 때까지(최대 30초) 기다린다. */
    public OpResult checkUpdate(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (!s.cfg.updatable()) return OpResult.error(409, "no-update-source", id + " has update.source=none");
        if (s.locked()) return OpResult.error(409, "locked", "locked by another launcher");
        if (Duration.between(s.lastManualCheck(), Instant.now()).compareTo(CHECK_GAP) < 0) {
            return OpResult.error(429, "too-many-checks", "wait " + CHECK_GAP.toSeconds() + "s between manual checks");
        }
        try {
            s.requestCheck(true).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            return OpResult.accepted("check is still running").with("update", s.updateStatus(false, false));
        }
        return OpResult.ok("checked").with("update", s.updateStatus(false, false));
    }

    /**
     * 적용 요청 — 202 를 먼저 돌려주고 진행한다(앱이 요청했으면 진행 중에 그 앱이 멈추므로). DESIGN §7.10.
     *
     * @param force 정지 확인 대기를 건너뛴다 — 관리자 토큰으로만(API 가 거른다), DESIGN §7.3
     */
    public OpResult applyUpdate(String id, String version, boolean force) {
        OpResult bad = check(id);
        if (bad != null) return bad;
        Supervisor s = sups.get(id);
        if (!s.cfg.updatable()) return OpResult.error(409, "no-update-source", id + " has update.source=none");
        if (!s.cfg.launchable()) return notLaunchable(s);
        Optional<Version> want = Version.parse(version);
        if (want.isEmpty()) return OpResult.error(400, "bad-version", "version is required: ?version=X.Y.Z");
        if (!s.depsRunning()) {
            return OpResult.error(409, "dependency-not-running", "dependencies of " + id + " are not running: " + s.cfg.deps().dependsOn());
        }
        Release r = s.latestRelease();
        if (r == null || !r.version().equals(want.get())) {
            // 모르는 버전이면 소스를 다시 확인한다. 단 마지막 확인이 CHECK_GAP 안이면 그 결과를 쓴다 — 틀린 버전으로 apply 를 거듭 불러
            // GitHub 호출 한도(비인증 시간당 60회)를 써 버리지 못하게(즉시 확인과 같은 간격).
            Instant last = s.lastCheckedAt();
            boolean fresh = last != null && Duration.between(last, Instant.now()).compareTo(CHECK_GAP) < 0;
            if (fresh && s.lastCheckError() != null) {
                return OpResult.error(503, "check-failed", "could not check for updates: " + s.lastCheckError());
            }
            if (!fresh) {
                try {
                    s.requestCheck(false).get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    return OpResult.error(503, "check-failed", "could not check for updates: " + e);
                }
                r = s.latestRelease();
            }
        }
        if (r == null || !r.version().equals(want.get())) {
            return OpResult.error(400, "version-mismatch", "the latest version is " + (r == null ? "unknown" : r.version())
                    + ", not " + version);
        }
        if (!s.available()) return OpResult.error(409, "not-newer", version + " is not newer than the running version");
        Release rel = r;
        s.submit(() -> s.startUpdate(rel, force));
        return OpResult.accepted("updating " + id + " to " + version + (force ? " (without waiting for stop-check)" : ""));
    }

    /** 정지 확인을 기다리는 업데이트를 취소한다. 대기 단계가 아니면 409 — 앱을 멈춘 뒤에는 취소할 수 없다. DESIGN §7.3. */
    public OpResult cancelUpdate(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (!s.requestCancel()) {
            return OpResult.error(409, "not-waiting", id + " has no update waiting for stop-check (only that stage can be cancelled)");
        }
        return OpResult.accepted("cancelling the update of " + id);
    }

    /** 일반 중지·재시작의 stop-check 대기를 취소한다. */
    public OpResult cancelLifecycle(String id, boolean appCaller) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (appCaller && !s.appLifecycleCancellable()) {
            return OpResult.error(403, "forbidden", "an app token may only cancel its own restart request");
        }
        if (!s.requestLifecycleCancel(appCaller)) {
            return OpResult.error(409, "not-waiting", id + " has no lifecycle request waiting for stop-check");
        }
        return OpResult.accepted("cancelling the lifecycle request for " + id);
    }

    // ═════════════════════════ 조회 ═════════════════════════

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Supervisor s : sups.values()) {
            Map<String, Object> m = s.status(false);
            m.put("requiredBy", List.copyOf(set.requiredBy(s.cfg.id())));
            out.add(m);
        }
        set.errors().forEach((id, why) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("state", AppState.CONFIG_ERROR.lower());
            m.put("reason", why);
            out.add(m);
        });
        return out;
    }

    public Optional<Map<String, Object>> detail(String id) {
        Supervisor s = sups.get(id);
        if (s == null) {
            if (!set.errors().containsKey(id)) return Optional.empty();
            return Optional.of(Map.of("id", id, "state", AppState.CONFIG_ERROR.lower(), "reason", set.errors().get(id)));
        }
        Map<String, Object> m = s.status(true);
        m.put("requiredBy", List.copyOf(set.requiredBy(id)));
        return Optional.of(m);
    }

    /** {@code GET /apps/{id}/update}. */
    public Optional<Map<String, Object>> updateStatus(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return Optional.empty();
        AppConfig c = s.cfg;
        boolean upd = c.updatable();
        // 원격 앱의 토큰은 조회 전용이다(DESIGN §9.6) · 승인 전 앱은 적용·재시작이 409 다
        Map<String, Object> m = s.updateStatus(upd && !c.remote() && c.appApi().allowCheck(), upd && c.launchable() && c.appApi().allowApply());
        m.put("canRestart", c.appApiOn() && c.launchable() && c.appApi().allowRestart());
        return Optional.of(m);
    }

    public Optional<AppConfig> config(String id) {
        Supervisor s = sups.get(id);
        return s == null ? Optional.empty() : Optional.of(s.cfg);
    }

    public Optional<String> logFile(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return Optional.empty();
        return Optional.ofNullable(s.logFilePath());
    }

    public Map<String, String> configErrors() {
        return set.errors();
    }

    /** 앱 범위 토큰이 맞는가 — app-api 가 켜지고 업데이트를 쓰거나 재시작 요청이 허용된 앱만. */
    public boolean appTokenValid(String id, String token) {
        Supervisor s = sups.get(id);
        if (s == null || !s.cfg.appApiOn()) return false;
        String want = appTokens.get(id);
        return want != null && Tokens.equal(want, token);
    }

    /**
     * 생명주기 알림의 토큰이 그 앱의 것인가 — 앱용 API 를 쓰지 않는 앱도(정상 종료·정지 확인 때문에 토큰을 받은 앱) 자기 알림은 보낼 수 있다.
     * 원격 앱의 조회 전용 토큰도 맞다(DESIGN §9.8).
     */
    public boolean lifecycleTokenValid(String id, String token) {
        String want = appTokens.get(id);
        return want != null && token != null && sups.containsKey(id) && Tokens.equal(want, token);
    }

    /** 앱이 기다리는 최대 시간(2초)보다 짧게 루프를 기다린다 — 넘으면 일은 루프에 남고 202 로 답한다. */
    static final Duration LIFECYCLE_WAIT = Duration.ofSeconds(1);
    static final int MAX_LIFECYCLE_REASON = 200;

    /** {@code POST /apps/{id}/lifecycle} — 앱의 생명주기 알림(DESIGN §9.8): {@code stopping}(종료 예고) · {@code alive}(생존). */
    public OpResult lifecycle(String id, Map<String, Object> body) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (s.locked()) return OpResult.error(409, "locked", "locked by another launcher");
        Object ev = body.get("event");
        if (!"stopping".equals(ev) && !"alive".equals(ev)) {
            return OpResult.error(400, "bad-event", "unknown event " + (ev == null ? "(none)" : "'" + ev + "'")
                    + " - this launcher knows: stopping, alive");
        }
        long pid = com.applauncher.util.Json.num(body, "pid", 0);
        if (!s.cfg.remote() && pid <= 0) return OpResult.error(400, "bad-request", "pid is required for an app on this PC");
        String why = body.get("reason") instanceof String r ? r.replaceAll("\\p{Cntrl}", " ").strip() : "";
        if (why.length() > MAX_LIFECYCLE_REASON) why = why.substring(0, MAX_LIFECYCLE_REASON);
        String w = why;
        try {
            if ("alive".equals(ev)) return s.call(() -> s.aliveNotice(pid)).get(LIFECYCLE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            return s.call(() -> s.stoppingNotice(pid, w)).get(LIFECYCLE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return OpResult.accepted("queued - the launcher is busy with this app");
        } catch (Exception e) {
            return OpResult.error(500, "internal", e.toString());
        }
    }

    /**
     * 앱 토큰을 새로 만든다 — 옛 토큰은 바로 거절되고(401), 다음 앱 기동부터 앱이 새 값을 받는다. 런처는 앱이 다시 뜰 때까지 옛 값으로 앱에
     * 말한다(정상 종료 · 정지 확인). 다른 런처가 잡은 앱의 토큰 파일은 건드리지 않는다.
     */
    public OpResult rotateAppToken(String id) {
        Supervisor s = sups.get(id);
        if (s == null) return OpResult.error(404, "unknown-app", "no app named " + id);
        if (s.locked()) return OpResult.error(409, "locked", "locked by another launcher - its token belongs to that launcher");
        try {
            String t = Tokens.create(s.layout.appTokenFile());
            appTokens.put(id, t);
            s.rotateAppToken(t);
            return OpResult.ok("rotated - the app receives the new token on its next start (restart it)");
        } catch (IOException e) {
            return OpResult.error(500, "io", e.getMessage());
        }
    }

    // ═════════════════════════ Peers ═════════════════════════

    @Override
    public AppState stateOf(String id) {
        Supervisor s = sups.get(id);
        return s == null ? AppState.CONFIG_ERROR : s.state();
    }

    @Override
    public boolean enabled(String id) {
        Supervisor s = sups.get(id);
        return s != null && s.cfg.enabled();
    }

    @Override
    public void stateChanged(String id, AppState from, AppState to) {
        boolean down = from == AppState.RUNNING && to != AppState.RUNNING;
        boolean up = to == AppState.RUNNING && from != AppState.RUNNING;
        if (!down && !up) return;
        for (String dep : set.requiredBy(id)) {
            Supervisor s = sups.get(dep);
            if (s != null) s.submit(() -> s.onDependencyChanged(id, up));
        }
    }

    @Override
    public String apiUrl() {
        return apiUrl;
    }

    @Override
    public int logKeepDays() {
        return settings.logKeepDays();
    }

    @Override
    public Set<String> inheritedEnvToDrop() {
        return inheritedEnvToDrop;
    }

    /** 테스트용. */
    CompletableFuture<Void> requestCheck(String id) {
        return sups.get(id).requestCheck(false);
    }
}
