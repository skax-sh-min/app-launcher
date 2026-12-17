package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherApi.Stamped;
import com.applauncher.console.launcher.LauncherException;
import com.applauncher.console.launcher.Models.AppSummary;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 대시보드 {@code /} — 앱 목록과 상태·버전·업데이트. 5초마다 목록 영역만 다시 읽는다(요약 카드·설정 오류 경고·연결 띠까지 한 조각, 런처 호출 한 번).
 * DESIGN §9.7 "화면".
 */
@Controller
public class DashboardController {

    /** 요약 카드 = 거르기. 주소({@code ?state=})에 남아 새로 고침·공유해도 같다. */
    public enum Filter {
        ALL("전체", a -> true),
        RUNNING("실행 중", a -> "running".equals(a.state())),
        PROBLEM("문제", a -> Fmt.PROBLEM.contains(a.state())),
        APPROVAL("승인 대기", a -> Boolean.FALSE.equals(a.approved()) && a.remoteHost() == null),
        UPDATE("업데이트", a -> Boolean.TRUE.equals(a.updateAvailable()));

        private final String label;
        private final Predicate<AppSummary> test;

        Filter(String label, Predicate<AppSummary> test) {
            this.label = label;
            this.test = test;
        }

        public String label() {
            return label;
        }

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Filter parse(String s) {
            for (Filter f : values()) {
                if (f.key().equals(s)) return f;
            }
            return ALL;
        }
    }

    public record Card(Filter filter, long count, boolean active) {
    }

    /** 설정 오류 앱 — 표 위의 경고로 따로 보인다. */
    public record ConfigError(String id, String reason) {
    }

    /**
     * @param at        목록을 받은 시각(런처에 닿지 못하면 마지막으로 받은 시각, 받은 적이 없으면 null)
     * @param connected false 면 "런처에 연결할 수 없음 — 마지막 정보" 띠를 보이고 작업 버튼을 막는다
     */
    public record View(List<AppSummary> rows, List<Card> cards, List<ConfigError> configErrors, Filter filter, Instant at,
                       boolean connected) {
    }

    private final LauncherApi api;

    public DashboardController(LauncherApi api) {
        this.api = api;
    }

    @GetMapping("/")
    String dashboard(@RequestParam(name = "state", defaultValue = "all") String state, HttpServletRequest req, HttpServletResponse res,
                     Model model) {
        model.addAttribute("view", view(Filter.parse(state)));
        Htmx.vary(res);
        return Htmx.request(req) ? "dashboard :: live" : "dashboard";
    }

    View view(Filter filter) {
        Stamped<List<AppSummary>> s;
        boolean connected = true;
        try {
            s = api.apps();
        } catch (LauncherException e) {
            if (!e.unreachable()) throw e;
            connected = false;
            s = api.lastApps();
        }
        List<AppSummary> all = s == null ? List.of() : s.value();
        List<AppSummary> apps = new ArrayList<>();
        List<ConfigError> errors = new ArrayList<>();
        for (AppSummary a : all) {
            if ("config-error".equals(a.state())) errors.add(new ConfigError(a.id(), a.reason()));
            else apps.add(a);
        }
        List<Card> cards = new ArrayList<>();
        for (Filter f : Filter.values()) cards.add(new Card(f, apps.stream().filter(f.test).count(), f == filter));
        List<AppSummary> rows = apps.stream().filter(filter.test).toList();
        return new View(rows, cards, errors, filter, s == null ? null : s.at(), connected);
    }
}
