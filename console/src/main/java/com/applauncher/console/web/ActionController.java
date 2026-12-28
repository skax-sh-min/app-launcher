package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherApi.Reply;
import com.applauncher.console.launcher.LauncherException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 수명주기 작업 — 시작·중지·재시작, 모두 시작·중지. 상태를 바꾸는 요청은 POST + CSRF 만. 런처는 {@code 202} 를 주므로 결과는 폴링이 따라간다 — 응답은
 * 토스트와 "목록이 바뀌었다" 이벤트(목록·상태 머리가 곧바로 다시 읽는다). 콘솔이 처리한 거절은 200 + 토스트다(htmx 는 4xx·5xx 를 교체하지 않는다).
 * DESIGN §9.7 "HTMX 쓰는 법 — 작업 버튼".
 *
 * <p>무거운 것은 서버가 그린 확인 모달을 {@code #modal} 로 받는다: 기대는 앱까지 중지(런처가 {@code has-running-dependents} 로 거절하면 그
 * 목록을 보인다), 콘솔 자신의 중지.
 */
@Controller
public class ActionController {

    private static final Logger log = LoggerFactory.getLogger(ActionController.class);

    private final LauncherApi api;
    private final Htmx htmx;
    private final ConsoleModel model;

    public ActionController(LauncherApi api, Htmx htmx, ConsoleModel model) {
        this.api = api;
        this.htmx = htmx;
        this.model = model;
    }

    @PostMapping("/apps/{id}/start")
    String start(@PathVariable String id, HttpServletRequest req, HttpServletResponse res, Model m) {
        AppController.checkId(id);
        return lifecycle("/apps/" + id + "/start", id + " 시작을 요청했습니다", req, res, m);
    }

    @PostMapping("/apps/{id}/restart")
    String restart(@PathVariable String id, HttpServletRequest req, HttpServletResponse res, Model m) {
        AppController.checkId(id);
        return lifecycle("/apps/" + id + "/restart", id + " 재시작을 요청했습니다", req, res, m);
    }

    @PostMapping("/apps/{id}/lifecycle/cancel")
    String cancelLifecycle(@PathVariable String id, HttpServletRequest req, HttpServletResponse res, Model m) {
        AppController.checkId(id);
        return lifecycle("/apps/" + id + "/lifecycle/cancel", id + " 작업의 대기 취소를 요청했습니다", req, res, m);
    }

    @PostMapping("/apps/{id}/stop")
    String stop(@PathVariable String id, @RequestParam(name = "cascade", defaultValue = "false") boolean cascade,
                HttpServletRequest req, HttpServletResponse res, Model m) {
        AppController.checkId(id);
        String path = "/apps/" + id + "/stop" + (cascade ? "?cascade=true" : "");
        return lifecycle(path, cascade ? id + " 와 기대는 앱들의 중지를 요청했습니다" : id + " 중지를 요청했습니다", req, res, m);
    }

    @PostMapping("/apps/start-all")
    String startAll(HttpServletRequest req, HttpServletResponse res, Model m) {
        return lifecycle("/apps/start-all", "모두 시작을 요청했습니다", req, res, m);
    }

    @PostMapping("/apps/stop-all")
    String stopAll(HttpServletRequest req, HttpServletResponse res, Model m) {
        return lifecycle("/apps/stop-all", "모두 중지를 요청했습니다 (기대는 앱부터)", req, res, m);
    }

    /** 확인 모달 — 콘솔 자신의 중지, 모두 중지. */
    @GetMapping("/apps/{id}/stop/confirm")
    String confirmStop(@PathVariable String id, Model m) {
        AppController.checkId(id);
        m.addAttribute("appId", id);
        return "fragments/modals :: stop-self";
    }

    @GetMapping("/apps/stop-all/confirm")
    String confirmStopAll() {
        return "fragments/modals :: stop-all";
    }

    private String lifecycle(String path, String done, HttpServletRequest req, HttpServletResponse res, Model m) {
        String actor = req.getRemoteAddr();
        Reply r;
        try {
            r = api.post(path, Duration.ofSeconds(60), actor);   // 원격 앱의 중지는 결과를 기다린다(런처 쪽 한도 + 여유)
        } catch (LauncherException e) {
            htmx.triggers().toast("danger", "런처에 연결할 수 없습니다 — 아무것도 하지 않았습니다").closeModal().apply(res);
            return done(req);
        }
        log.info("{} POST {} -> {} {}", actor, path, r.status(), r.code());
        if (r.ok()) {
            htmx.triggers().toast("success", done).appsChanged().closeModal().apply(res);
            return done(req);
        }
        if (r.status() == 409 && "has-running-dependents".equals(r.code())) {
            // 기대는 앱까지 멈출지 묻는다 — 멈출 앱 목록과 함께
            m.addAttribute("appId", path.substring("/apps/".length(), path.indexOf("/stop")));
            m.addAttribute("dependents", dependents(r));
            res.setHeader("HX-Retarget", "#modal");
            res.setHeader("HX-Reswap", "innerHTML");
            return "fragments/modals :: cascade";
        }
        htmx.triggers().toast("warning", model.text(r.code(), r.message())).closeModal().apply(res);
        return done(req);
    }

    @SuppressWarnings("unchecked")
    private static List<String> dependents(Reply r) {
        Object d = r.body().get("dependents");
        return d instanceof List<?> l ? (List<String>) l : List.of();
    }

    /** htmx 요청이면 빈 조각(버튼은 {@code hx-swap="none"}), 아니면(스크립트가 꺼진 브라우저) 원래 화면으로. */
    private static String done(HttpServletRequest req) {
        if (Htmx.request(req)) return "fragments/common :: nothing";
        return "redirect:/";
    }
}
