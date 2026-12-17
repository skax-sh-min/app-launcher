package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

/**
 * 화면을 그리다 런처에 닿지 못했거나 런처가 거절했을 때.
 *
 * <ul>
 *   <li>htmx 요청(폴링 등) — 화면은 그대로 두고({@code HX-Reswap: none}) 위쪽에 "런처에 연결할 수 없음" 띠를 {@code hx-swap-oob} 로 얹는다. 폴링은
 *       계속한다 — 런처가 돌아오면 다음 조각이 띠를 지운다. htmx 는 4xx·5xx 를 교체하지 않으므로 200 으로 돌려준다.</li>
 *   <li>전체 페이지 — 오류 화면.</li>
 * </ul>
 */
@ControllerAdvice
public class LauncherErrors {

    private final ConsoleModel model;
    private final Htmx htmx;

    public LauncherErrors(ConsoleModel model, Htmx htmx) {
        this.model = model;
        this.htmx = htmx;
    }

    @ExceptionHandler(LauncherException.class)
    String launcherFailed(LauncherException e, HttpServletRequest req, HttpServletResponse res, Model m) {
        if (Htmx.request(req)) {
            res.setHeader("HX-Reswap", "none");
            if (e.unreachable()) {
                m.addAttribute("since", Instant.now());
                return "fragments/common :: unreachable-oob";
            }
            htmx.triggers().toast("danger", model.text(e.code(), e.getMessage())).apply(res);
            return "fragments/common :: nothing";
        }
        res.setStatus(e.unreachable() ? HttpServletResponse.SC_SERVICE_UNAVAILABLE : HttpServletResponse.SC_BAD_GATEWAY);
        m.addAttribute("title", e.unreachable() ? "런처에 연결할 수 없습니다" : "런처가 요청을 거절했습니다");
        m.addAttribute("detail", e.unreachable() ? "런처가 멈췄거나 아직 시작하지 않았습니다. 잠시 뒤 다시 읽으세요." : model.text(e.code(), e.getMessage()));
        return "error";
    }
}
