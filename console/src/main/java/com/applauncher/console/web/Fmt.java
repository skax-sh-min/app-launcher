package com.applauncher.console.web;

import com.applauncher.console.launcher.Models.AppSummary;
import com.applauncher.console.launcher.Models.Health;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 화면에 보이는 글자 — 상태 이름·색·아이콘, 시간, 앱 종류. 템플릿에서 {@code ${@fmt.…}}. */
@Component("fmt")
public class Fmt {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    /** 상태 표시 — 색만으로 가르지 않고 아이콘과 글자를 함께 쓴다(DESIGN §9.7 "상태 표시"). */
    public record Badge(String label, String color, String icon) {
        /** 밝은 배경에는 어두운 글자. */
        public String textClass() {
            return Set.of("warning", "info", "light").contains(color) ? "text-dark" : "";
        }
    }

    /** 바뀌는 중인 상태 — 상세 화면의 상태 머리를 2초마다 다시 읽는다. */
    static final Set<String> CHANGING = Set.of("starting", "waiting", "restarting", "updating");
    /** 대시보드의 "문제" 카드. */
    static final Set<String> PROBLEM = Set.of("unhealthy", "failed", "offline");

    public Badge badge(String state) {
        if (state == null) return new Badge("알 수 없음", "secondary", "bi-question-circle");
        return switch (state) {
            case "running" -> new Badge("실행 중", "success", "bi-check-circle-fill");
            case "starting" -> new Badge("시작 중", "info", "bi-hourglass-split");
            case "waiting" -> new Badge("선행 앱 대기", "info", "bi-hourglass-split");
            case "restarting" -> new Badge("재시작 대기", "info", "bi-arrow-repeat");
            case "updating" -> new Badge("업데이트 중", "primary", "bi-cloud-arrow-down");
            case "unhealthy" -> new Badge("응답 없음", "warning", "bi-exclamation-triangle-fill");
            case "offline" -> new Badge("오프라인", "secondary", "bi-plug");
            case "stopped" -> new Badge("중지", "light", "bi-stop-circle");
            case "failed" -> new Badge("실패", "danger", "bi-x-octagon-fill");
            case "config-error" -> new Badge("설정 오류", "danger", "bi-file-earmark-x");
            default -> new Badge(state, "secondary", "bi-question-circle");
        };
    }

    /** 마지막 업데이트 결과(§7.9) — {@code ok} · {@code rolled-back} · {@code rejected} · {@code interrupted}. */
    public Badge result(String status) {
        if (status == null) return new Badge("없음", "light", "bi-dash-circle");
        return switch (status) {
            case "ok" -> new Badge("완료", "success", "bi-check-circle-fill");
            case "rolled-back" -> new Badge("되돌림", "warning", "bi-arrow-counterclockwise");
            case "rejected" -> new Badge("거절됨", "danger", "bi-x-octagon-fill");
            case "interrupted" -> new Badge("중단됨", "secondary", "bi-slash-circle");
            default -> new Badge(status, "secondary", "bi-question-circle");
        };
    }

    /** {@code 12.3 MB}. */
    public String bytes(Long n) {
        if (n == null) return "—";
        if (n < 1024) return n + " B";
        double v = n;
        String[] units = {"KB", "MB", "GB"};
        int u = -1;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        return String.format(java.util.Locale.ROOT, "%.1f %s", v, units[u]);
    }

    /** 설정이 언제 반영되는가 — {@code now} · {@code next-start} · {@code next-update}. */
    public String applies(Object applies) {
        if (applies == null) return "";
        return switch (applies.toString()) {
            case "now" -> "즉시";
            case "next-start" -> "다음 시작부터";
            case "next-update" -> "다음 업데이트부터";
            default -> applies.toString();
        };
    }

    /** 승인 대기인가 — 원격 앱은 승인할 것이 없다. */
    public boolean pendingApproval(Boolean approved, String remoteHost) {
        return Boolean.FALSE.equals(approved) && remoteHost == null;
    }

    public boolean changing(String state) {
        return state != null && CHANGING.contains(state);
    }

    /** 앱 종류 — 원격 · 자동 등록 · 업데이트 · 실행 전용. */
    public String kind(AppSummary a) {
        if (a.remoteHost() != null) return "원격 " + a.remoteHost();
        String base = a.updateSource() == null || a.updateSource().equals("none") ? "실행 전용" : "업데이트";
        return "registered".equals(a.origin()) ? "자동 등록 · " + base : base;
    }

    /** 상태 확인 한 줄 — {@code 12ms · 3초 전} / {@code 무응답 3회} / {@code —}. */
    public String health(Health h) {
        if (h == null || h.url() == null) return "—";
        if (h.lastAt() == null) return "아직 안 함";
        if (Boolean.TRUE.equals(h.lastOk())) return (h.lastMillis() == null ? "" : h.lastMillis() + "ms · ") + ago(h.lastAt());
        int n = h.consecutiveFailures() == null ? 0 : h.consecutiveFailures();
        String err = h.lastError() == null || h.lastError().isBlank() ? "무응답" : shorten(h.lastError(), 40);
        return n > 1 ? err + " " + n + "회" : err;
    }

    /** {@code 3초 전} · {@code 5분 전} · {@code 2시간 전} · {@code 3일 전}. */
    public String ago(String iso) {
        Instant t = parse(iso);
        if (t == null) return "";
        return span(Duration.between(t, Instant.now())) + " 전";
    }

    /** 그때부터 지금까지 — {@code 3일 2시간}. */
    public String since(String iso) {
        Instant t = parse(iso);
        return t == null ? "" : span(Duration.between(t, Instant.now()));
    }

    /** 지금부터 그때까지 — {@code 5초 뒤}. */
    public String until(String iso) {
        Instant t = parse(iso);
        if (t == null) return "";
        Duration d = Duration.between(Instant.now(), t);
        return d.toSeconds() < 1 ? "곧" : span(d) + " 뒤";
    }

    public String clock(Instant t) {
        return t == null ? "" : CLOCK.format(t);
    }

    public String stamp(String iso) {
        Instant t = parse(iso);
        return t == null ? "" : STAMP.format(t);
    }

    /** 로그 줄들을 한 덩어리 글자로 — {@code <pre>} 에 {@code th:text} 로 넣는다(이스케이프된다). */
    public String lines(List<String> lines) {
        return lines == null ? "" : String.join("\n", lines);
    }

    public String list(List<String> items) {
        return items == null || items.isEmpty() ? "" : String.join(", ", items);
    }

    static String span(Duration d) {
        long s = Math.max(0, d.toSeconds());
        if (s < 60) return s + "초";
        if (s < 3600) return s / 60 + "분";
        if (s < 86_400) return s / 3600 + "시간" + (s % 3600 / 60 > 0 ? " " + s % 3600 / 60 + "분" : "");
        return s / 86_400 + "일" + (s % 86_400 / 3600 > 0 ? " " + s % 86_400 / 3600 + "시간" : "");
    }

    private static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
