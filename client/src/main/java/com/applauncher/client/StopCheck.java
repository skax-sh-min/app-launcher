package com.applauncher.client;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 정지 확인 응답을 만든다 — DESIGN §7.6. {@link StopGuard} 들을 차례로 묻고 첫 "바쁨" 의 사유를 쓴다. guard 가 예외를 던지면 바쁨으로 본다 —
 * 판정할 수 없을 때는 멈추지 않는 쪽을 고른다(§7.3).
 */
public final class StopCheck {

    static final int MAX_REASON = 200;

    private StopCheck() {
    }

    /** @param reason 바쁠 때만, 사람이 읽을 한 줄 */
    public record Answer(boolean ready, String reason) {
        /** {@code {"ready":true}} 또는 {@code {"ready":false,"reason":"…"}}. */
        public Map<String, Object> body() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ready", ready);
            if (!ready) m.put("reason", reason);
            return m;
        }

        public String json() {
            return Json.write(body());
        }
    }

    public static Answer evaluate(List<? extends StopGuard> guards) {
        for (StopGuard g : guards) {
            Optional<String> busy;
            try {
                busy = g.busyReason();
            } catch (RuntimeException e) {
                return new Answer(false, clip("could not tell whether it is safe to stop (" + g.getClass().getSimpleName() + ": " + e + ")"));
            }
            if (busy != null && busy.isPresent()) {
                String r = busy.get().isBlank() ? "busy" : busy.get();
                return new Answer(false, clip(r));
            }
        }
        return new Answer(true, null);
    }

    static String clip(String s) {
        String one = s.replaceAll("[\\r\\n]+", " ").strip();
        return one.length() > MAX_REASON ? one.substring(0, MAX_REASON) + "…" : one;
    }
}
