package com.applauncher.client;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 런처 접속 — 자동 등록(DESIGN §9.6)의 진행과 결과를 들고, 앱 화면의 [런처 접속] 버튼이 등록을 지금 다시 하게 한다(DESIGN §9.8.7).
 *
 * <p>앱이 준비되면 {@link #begin} 이 백그라운드 재시도(1·2·4·8분, 5회)를 시작한다. 재시도를 다 쓰고 그만뒀거나(런처가 늦게 떴다) 런처가
 * 거절했으면(원인을 고친 뒤) 관리자가 버튼으로 {@link #connect} 를 부른다 — 한 번 바로 묻는다. 재시도 중이면 기다리지 않고 지금 묻는다.
 * 이미 연결됐거나 런처가 띄운 앱이면 아무것도 하지 않는다. 등록 요청은 늘 같은 내용 하나다(자동 등록과 같다).
 *
 * <p>스레드: 등록 요청은 이 객체의 스레드 하나({@code app-launcher-register})에서만 보낸다 — 버튼을 여러 번 눌러도 요청이 겹치지 않는다.
 */
public final class LauncherConnection {

    private static final Logger LOG = Logger.getLogger(LauncherConnection.class.getName());

    /** 상태. */
    public enum State {
        /** 앱이 아직 준비되지 않았다 — 준비되면 자동 등록이 시작된다. */
        NOT_READY,
        /** 런처가 띄운 앱 — 이미 등록돼 있다. 접속할 일이 없다. */
        MANAGED,
        /** 자동 등록을 하지 않는다(꺼짐, {@code java -jar} 가 아님 등) — {@code message} 가 사유. */
        OFF,
        /** 런처에 묻는 중이거나 다음 재시도를 기다린다. */
        CONNECTING,
        /** 런처가 이 프로세스를 감시한다(토큰을 받았다). */
        CONNECTED,
        /** 런처가 이 앱 id 를 알지만 이 프로세스는 감시하지 않는다(사람이 쓴 설정 · {@code enabled=false}). */
        KNOWN,
        /** 런처가 거절했다 — {@code code} · {@code message}. 원인을 고친 뒤 다시 접속할 수 있다. */
        REFUSED,
        /** 정해진 횟수 동안 런처가 답하지 않아 그만뒀다 — 런처를 띄운 뒤 다시 접속할 수 있다. */
        NO_LAUNCHER
    }

    /**
     * 화면에 보일 상태.
     *
     * @param code          런처가 준 code(거절 사유 등). 없으면 null
     * @param launcherUrl   묻는(물은) 런처 주소. 모르면 null
     * @param attempts      이번 접속에서 보낸 등록 요청 수
     * @param lastAttemptAt 마지막 요청 시각. 없으면 null
     * @param nextAttemptAt 다음 자동 재시도 시각. 없으면 null
     */
    public record Status(State state, String message, String code, String launcherUrl, int attempts, Instant lastAttemptAt,
                         Instant nextAttemptAt) {
        /** [런처 접속] 버튼을 켤 수 있는가 — 연결 전이고 자동 등록을 하는 앱. */
        public boolean canConnect() {
            return state == State.CONNECTING || state == State.KNOWN || state == State.REFUSED || state == State.NO_LAUNCHER;
        }
    }

    private final Object lock = new Object();
    private State state = State.NOT_READY;
    private String message = "the app is not ready yet";
    private String code;
    private int attempts;
    private Instant lastAttemptAt;
    private Instant nextAttemptAt;
    /** 끝난 요청 수 — {@link #connect} 가 자기가 부른 요청의 결과를 기다린다. */
    private long finished;
    private boolean wakeUp;
    private LauncherRegistration registration;
    private Consumer<LauncherRegistration.Result> onAnswer;
    private Thread worker;

    /** 지금 상태 — 어느 스레드에서나. */
    public Status status() {
        synchronized (lock) {
            return snapshot();
        }
    }

    private Status snapshot() {
        return new Status(state, message, code, registration == null ? null : registration.launcherUrl(), attempts, lastAttemptAt,
                state == State.CONNECTING ? nextAttemptAt : null);
    }

    /** 런처가 띄운 앱이다. */
    public void markManaged(String why) {
        set(State.MANAGED, why);
    }

    /** 자동 등록을 하지 않는다. */
    public void markOff(String why) {
        set(State.OFF, why);
    }

    private void set(State s, String why) {
        synchronized (lock) {
            state = s;
            message = why;
            code = null;
            lock.notifyAll();
        }
    }

    /**
     * 자동 등록을 시작한다 — 백그라운드에서 정해진 횟수까지(간격 {@link RegistrationSettings#retryDelays()}). 등록하지 않을 사유가 있으면
     * {@link State#OFF} 로 두고 null.
     *
     * @param onAnswer 런처가 답할 때마다(받아들임 · known · 거절) — 받아들였으면 토큰을 쓴다
     * @return 등록 스레드
     */
    public Thread begin(LauncherRegistration registration, Consumer<LauncherRegistration.Result> onAnswer) {
        String skip = registration.skipReason();
        synchronized (lock) {
            this.registration = registration;
            this.onAnswer = onAnswer;
            if (skip != null) {
                LOG.log(Level.INFO, "[app-launcher] not registering with a launcher: {0}", skip);
                state = State.OFF;
                message = skip;
                return null;
            }
            return startWorker(registration.settings().retryDelays());
        }
    }

    /**
     * [런처 접속] — 지금 한 번 묻는다. 재시도를 기다리는 중이면 기다림을 끊고 지금 묻는다. 연결됐거나 · 런처가 띄운 앱이거나 · 자동 등록을
     * 하지 않거나 · 준비 전이면 아무것도 하지 않는다. 런처의 답을 최대 {@code wait} 만큼 기다린다(넘으면 {@link State#CONNECTING} 으로 돌아온다
     * — 결과는 나중에 {@link #status()}).
     */
    public Status connect(Duration wait) {
        long deadline = System.nanoTime() + Math.max(0, wait.toNanos());
        synchronized (lock) {
            if (registration == null || state == State.CONNECTED || state == State.MANAGED || state == State.OFF) return snapshot();
            long target = finished + 1;
            if (worker != null && worker.isAlive()) {
                wakeUp = true;                                   // 재시도를 기다리는 중이면 지금 묻는다
            } else {
                attempts = 0;
                startWorker(List.of());                          // 한 번만 — 버튼은 사람이 다시 누른다
            }
            state = State.CONNECTING;
            message = "asking the launcher at " + registration.launcherUrl();
            lock.notifyAll();
            while (finished < target) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    lock.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return snapshot();
        }
    }

    /**
     * 런처가 이 앱을 잃었다(생존 알림에 {@code 401} — 설정 파일을 지우고 런처를 다시 띄웠거나 런처 home 을 다시 설치했다) — 연결된 앱이면 등록을
     * 처음부터 다시 한다(재시도 규칙 그대로, DESIGN §9.8.3). 연결된 상태가 아니면 아무것도 하지 않는다.
     */
    public void lost(String why) {
        synchronized (lock) {
            if (state != State.CONNECTED || registration == null || worker != null && worker.isAlive()) return;
            LOG.log(Level.INFO, "[app-launcher] {0} - registering again", why);
            attempts = 0;
            startWorker(registration.settings().retryDelays());
            message = why + " - registering again";
            lock.notifyAll();
        }
    }

    private Thread startWorker(List<Duration> delays) {
        state = State.CONNECTING;
        message = "asking the launcher at " + registration.launcherUrl();
        LauncherRegistration r = registration;
        Thread t = new Thread(() -> run(r, delays), "app-launcher-register");
        t.setDaemon(true);
        worker = t;
        t.start();
        return t;
    }

    /** 정해진 횟수까지 묻는다 — 답을 받으면 끝. 사이에는 다음 간격만큼 기다리되 [런처 접속]이 깨우면 바로 묻는다. */
    private void run(LauncherRegistration r, List<Duration> delays) {
        boolean missingLogged = false;
        for (int i = 0; i <= delays.size(); i++) {
            if (i > 0 && !pause(delays.get(i - 1))) return;
            String retry = i < delays.size() ? "trying again in " + delays.get(i).toSeconds() + "s" : "giving up";
            LauncherRegistration.Result res = null;
            String failure = null;
            boolean busy = false;
            synchronized (lock) {
                attempts++;
                lastAttemptAt = Instant.now();
            }
            try {
                res = r.registerOnce();
                busy = res.status() == 429 || res.status() / 100 == 5;
                if (busy) {
                    LOG.log(Level.INFO, "[app-launcher] the launcher cannot take the registration now ({0}) - {1}",
                            new Object[] {res.message(), retry});
                }
            } catch (IOException e) {
                failure = e.getClass().getSimpleName();
                if (!missingLogged) {
                    LOG.log(Level.INFO, "[app-launcher] no launcher at {0} ({1}) - {2}", new Object[] {r.launcherUrl(), failure, retry});
                    missingLogged = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finish(State.NO_LAUNCHER, "interrupted", null);
                return;
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "[app-launcher] registration failed: {0}", e.toString());
                finish(State.REFUSED, "registration failed: " + e, null);
                return;
            }
            if (res != null && !busy) {
                r.log(res);
                Consumer<LauncherRegistration.Result> cb;
                synchronized (lock) {
                    cb = onAnswer;
                }
                if (cb != null) cb.accept(res);
                if (res.accepted()) finish(State.CONNECTED, describe(res, r), res.code());
                else if ("known".equals(res.result())) finish(State.KNOWN, res.message(), res.code());
                else finish(State.REFUSED, res.message(), res.code());
                return;
            }
            boolean last = i == delays.size();
            String why = busy ? "the launcher is busy (" + res.status() + ")" : "no launcher at " + r.launcherUrl() + " (" + failure + ")";
            synchronized (lock) {
                finished++;
                nextAttemptAt = last ? null : Instant.now().plus(delays.get(i));
                if (!last) {
                    message = why + " - " + retry;
                    code = busy ? res.code() : null;
                }
                lock.notifyAll();
            }
        }
        if (!delays.isEmpty()) {
            LOG.log(Level.INFO, "[app-launcher] no launcher answered after {0} attempt(s) - not registering; the app runs without a launcher"
                    + " (use the launcher connect button or restart the app to try again)", delays.size() + 1);
        }
        finish(State.NO_LAUNCHER, "no launcher answered at " + r.launcherUrl() + " - start the launcher, then connect again", null);
    }

    /** 다음 시도까지 기다린다 — [런처 접속]이 깨우면 일찍 돌아온다. 끊겼으면 false. */
    private boolean pause(Duration d) {
        long deadline = System.nanoTime() + d.toNanos();
        synchronized (lock) {
            while (!wakeUp) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    lock.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            wakeUp = false;
            return true;
        }
    }

    private void finish(State s, String why, String c) {
        synchronized (lock) {
            state = s;
            message = why;
            code = c;
            nextAttemptAt = null;
            finished++;
            wakeUp = false;
            lock.notifyAll();
        }
    }

    private static String describe(LauncherRegistration.Result res, LauncherRegistration r) {
        String how = res.remote() ? "watched by the launcher on another PC (it can ask this app to shut down)"
                : Boolean.FALSE.equals(res.approved()) ? "watched; the launcher starts it only after approval (launcher --ctl approve " + res.appId() + ")"
                : "watched and managed by the launcher";
        return res.result() + " as " + res.appId() + " at " + r.launcherUrl() + " - " + how;
    }
}
