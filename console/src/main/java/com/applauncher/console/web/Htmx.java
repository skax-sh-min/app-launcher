package com.applauncher.console.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * htmx 와 주고받는 헤더 — DESIGN §9.7 "HTMX 쓰는 법".
 *
 * <ul>
 *   <li>같은 주소가 전체 페이지와 조각을 돌려준다 — {@code HX-Request} 가 있으면 조각. 그래서 응답에 {@code Vary: HX-Request}.</li>
 *   <li>알림은 {@code HX-Trigger: {"toast":{"level","message"}}} — {@code app.js} 가 Bootstrap 토스트로 보인다.</li>
 * </ul>
 */
@Component
public class Htmx {

    private final JsonMapper json;

    public Htmx(JsonMapper json) {
        this.json = json;
    }

    public static boolean request(HttpServletRequest req) {
        return req.getHeader("HX-Request") != null;
    }

    /** 이 요청이 바꿀 자리 — htmx 4 의 {@code 태그#id} 와 이전의 {@code id} 를 모두 받는다. */
    public static String target(HttpServletRequest req) {
        String t = req.getHeader("HX-Target");
        if (t == null) return "";
        int hash = t.indexOf('#');
        return hash < 0 ? t : t.substring(hash + 1);
    }

    public static void vary(HttpServletResponse res) {
        res.addHeader("Vary", "HX-Request");
    }

    /** HTTP 헤더는 ISO-8859-1 이다 — 한국어 알림은 JSON 의 유니코드 이스케이프(역슬래시 u + 16진 넷)로 싣는다(htmx 가 JSON 으로 풀어 읽는다). */
    static String ascii(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    /** 응답 뒤에 일으킬 이벤트들. */
    public Triggers triggers() {
        return new Triggers();
    }

    /** {@code HX-Trigger} 에 실을 이벤트 — 순서대로. */
    public final class Triggers {
        private final Map<String, Object> events = new LinkedHashMap<>();

        public Triggers toast(String level, String message) {
            events.put("toast", Map.of("level", level, "message", message));
            return this;
        }

        /** 목록·상태 조각이 바로 다시 읽게 한다(폴링 주기를 기다리지 않고). */
        public Triggers appsChanged() {
            events.put("apps-changed", true);
            return this;
        }

        public Triggers closeModal() {
            events.put("close-modal", true);
            return this;
        }

        public void apply(HttpServletResponse res) {
            if (!events.isEmpty()) res.setHeader("HX-Trigger", ascii(json.writeValueAsString(events)));
        }
    }
}
