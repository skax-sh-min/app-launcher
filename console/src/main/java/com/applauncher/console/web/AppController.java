package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherException;
import com.applauncher.console.launcher.Models.AppDetail;
import com.applauncher.console.launcher.Models.LogView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * 앱 상세 {@code /apps/{id}/{tab}} — 위쪽은 상태 머리(바뀌는 중이면 2초, 아니면 10초마다), 아래는 탭. 탭은 {@code hx-get} + {@code hx-push-url}
 * 이라 뒤로 가기·새로 고침·주소 공유가 된다. DESIGN §9.7.
 *
 * <p>뷰 이름은 코드의 상수뿐이다 — 요청 값(탭 이름)으로 뷰 이름을 만들면 Thymeleaf 가 그 안의 전처리 식을 실행할 수 있다. 탭은 enum 으로 받는다.
 */
@Controller
public class AppController {

    public static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    static final List<Integer> TAILS = List.of(200, 500, 2000);

    /** 탭 — 이름 · 조각(상수). 업데이트·설정·승인 탭은 다음 단계(§9.7 구현 순서 3·4). */
    public enum Tab {
        OVERVIEW("개요", "app/overview :: tab"),
        LOGS("로그", "app/logs :: tab");

        private final String label;
        private final String fragment;

        Tab(String label, String fragment) {
            this.label = label;
            this.fragment = fragment;
        }

        public String label() {
            return label;
        }

        public String path() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** 전체 페이지에 끼울 조각의 템플릿 — 상수. */
        public String template() {
            return fragment.substring(0, fragment.indexOf(" ::"));
        }

        static Tab parse(String s) {
            for (Tab t : values()) {
                if (t.path().equals(s)) return t;
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such tab");
        }
    }

    private final LauncherApi api;

    public AppController(LauncherApi api) {
        this.api = api;
    }

    @GetMapping("/apps/{id}")
    String app(@PathVariable String id) {
        checkId(id);
        return "redirect:/apps/" + id + "/overview";
    }

    /** 상태 머리만 — 폴링. */
    @GetMapping("/apps/{id}/header")
    String header(@PathVariable String id, HttpServletResponse res, Model model) {
        checkId(id);
        AppDetail app = detail(id);
        model.addAttribute("app", app);
        model.addAttribute("headerPoll", headerPoll(app));
        model.addAttribute("partial", true);     // 런처가 돌아왔으면 "연결할 수 없음" 띠를 지운다
        Htmx.vary(res);
        return "app/detail :: header";
    }

    @GetMapping("/apps/{id}/{tab}")
    String tab(@PathVariable String id, @PathVariable String tab, @RequestParam(name = "tail", defaultValue = "200") int tail,
               @RequestParam(name = "follow", defaultValue = "false") boolean follow, HttpServletRequest req, HttpServletResponse res,
               Model model) {
        checkId(id);
        Tab t = Tab.parse(tab);
        AppDetail app = detail(id);
        model.addAttribute("app", app);
        model.addAttribute("headerPoll", headerPoll(app));
        model.addAttribute("tab", t);
        model.addAttribute("tabs", Tab.values());
        if (t == Tab.LOGS) {
            int n = TAILS.contains(tail) ? tail : 200;
            model.addAttribute("tail", n);
            model.addAttribute("tails", TAILS);
            model.addAttribute("follow", follow);
            model.addAttribute("logs", logs(id, n));
        }
        Htmx.vary(res);
        // 탭 영역만(탭을 누름 · 폴링) 또는 전체 페이지
        if (Htmx.request(req) && Htmx.target(req).equals("tab-content")) return t.fragment;
        if (Htmx.request(req) && Htmx.target(req).equals("log-body")) return "app/logs :: body";
        return "app/detail";
    }

    private AppDetail detail(String id) {
        try {
            return api.app(id);
        } catch (LauncherException e) {
            if (e.status() == 404) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no app named " + id);
            throw e;
        }
    }

    private LogView logs(String id, int tail) {
        try {
            return api.logs(id, tail);
        } catch (LauncherException e) {
            if (e.unreachable()) throw e;
            return new LogView(null, List.of());
        }
    }

    /**
     * 상태 머리의 폴링 — 바뀌는 중이면 2초, 아니면 10초. 템플릿의 {@code th:hx-*} 는 Thymeleaf 의 제한 모드로 계산되어 빈 참조를 쓸 수 없으므로
     * 여기서 고른다.
     */
    static String headerPoll(AppDetail app) {
        return (Fmt.CHANGING.contains(app.state()) ? "every 2s" : "every 10s") + ", apps-changed from:body, visible-again from:body";
    }

    static void checkId(String id) {
        if (!ID.matcher(id).matches()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no app named " + id);
    }
}
