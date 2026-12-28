package com.applauncher.spring;

import com.applauncher.client.LauncherRequestGuard;
import com.applauncher.client.LauncherRequestGuard.Decision;
import com.applauncher.client.StopCheck;
import com.applauncher.client.StopGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 런처가 이 앱에 보내는 요청 — DESIGN §7.6.
 * <ul>
 *   <li>{@code GET {base-path}/stop-check} — 업데이트·중지·재시작 전 "지금 멈춰도 되는가". 앱의 {@link StopGuard} 빈을 모두 묻는다.
 *       상태를 바꾸지 않는다.</li>
 *   <li>{@code POST {base-path}/shutdown} — 202 를 먼저 돌려주고 정상 종료({@link LauncherShutdown}).</li>
 *   <li>{@code GET {base-path}/health} — 자동 등록한 앱의 상태 확인(DESIGN §9.6). 토큰 없이, 런처일 수 있는 주소에서 온 요청에 200.</li>
 * </ul>
 * 확인은 {@link LauncherRequestGuard}(루프백 · 프록시 거절 · 토큰). 응답 JSON 은 직접 쓴다 — 앱의 Jackson 버전에 기대지 않게.
 */
@RestController
@RequestMapping("${app-launcher.base-path:/internal/launcher}")
public class LauncherEndpoints {

    private static final Logger LOG = Logger.getLogger(LauncherEndpoints.class.getName());
    private static final MediaType TEXT = new MediaType("text", "plain", StandardCharsets.UTF_8);
    private static final MediaType JSON = new MediaType("application", "json", StandardCharsets.UTF_8);

    private final LauncherRequestGuard guard;
    private final ObjectProvider<StopGuard> stopGuards;
    private final LauncherShutdown shutdown;
    private final ApplicationEventPublisher events;
    private final java.util.concurrent.atomic.AtomicBoolean shutdownStarted = new java.util.concurrent.atomic.AtomicBoolean();

    public LauncherEndpoints(LauncherRequestGuard guard, ObjectProvider<StopGuard> stopGuards, LauncherShutdown shutdown,
                             ApplicationEventPublisher events) {
        this.guard = guard;
        this.stopGuards = stopGuards;
        this.shutdown = shutdown;
        this.events = events;
    }

    @GetMapping("/stop-check")
    public ResponseEntity<String> stopCheck(HttpServletRequest req) {
        ResponseEntity<String> denied = deny(req);
        if (denied != null) return denied;
        List<StopGuard> guards = stopGuards.orderedStream().toList();
        StopCheck.Answer a = StopCheck.evaluate(guards);
        return ResponseEntity.ok().contentType(JSON).body(a.json());
    }

    @GetMapping("/health")
    public ResponseEntity<String> health(HttpServletRequest req) {
        Decision d = guard.checkHealth(req.getRemoteAddr(), req.getHeader("X-Forwarded-For"));
        return switch (d) {
            case ALLOW -> ResponseEntity.ok().contentType(JSON).body("{\"status\":\"UP\"}");
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(TEXT).body("not found\n");
            case FORBIDDEN -> ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(TEXT).body("forbidden\n");
        };
    }

    @PostMapping("/shutdown")
    public ResponseEntity<String> shutdown(HttpServletRequest req) {
        ResponseEntity<String> denied = deny(req);
        if (denied != null) return denied;
        // 종료는 한 번만 시작한다 — 런처가 다시 보내거나 요청이 겹쳐도 종료 작업(스레드·이벤트)이 늘지 않게. 두 번째부터도 202 다.
        if (shutdownStarted.compareAndSet(false, true)) {
            events.publishEvent(new LauncherShutdownRequestedEvent(this, req.getRemoteAddr()));
            shutdown.exitLater("app-launcher requested a graceful shutdown");
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).contentType(TEXT).body("bye\n");
    }

    /** 통과면 null. */
    private ResponseEntity<String> deny(HttpServletRequest req) {
        Decision d = guard.check(req.getRemoteAddr(), req.getHeader("X-Forwarded-For"), req.getHeader(LauncherRequestGuard.TOKEN_HEADER));
        return switch (d) {
            case ALLOW -> null;
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(TEXT).body("not found\n");
            case FORBIDDEN -> {
                LOG.log(Level.WARNING, "[app-launcher] refused {0} from {1} (not loopback, through a proxy or a wrong token)",
                        new Object[] {req.getRequestURI(), req.getRemoteAddr()});
                yield ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(TEXT).body("forbidden\n");
            }
        };
    }
}
