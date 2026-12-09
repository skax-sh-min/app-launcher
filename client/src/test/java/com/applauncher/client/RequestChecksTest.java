package com.applauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.client.LauncherRequestGuard.Decision;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** DESIGN §7.6 — 런처가 보낸 요청의 확인과 정지 확인 응답. */
class RequestChecksTest {

    private static final String TOKEN = "a".repeat(64);

    private static LauncherRequestGuard guard(boolean enabled, String token) {
        return new LauncherRequestGuard(new LauncherSettings(enabled, "http://127.0.0.1:7070", token, "app", null));
    }

    @Test
    void onlyLoopbackRequestsWithTheAppTokenPass() {
        LauncherRequestGuard g = guard(true, TOKEN);
        assertEquals(Decision.ALLOW, g.check("127.0.0.1", null, TOKEN));
        assertEquals(Decision.ALLOW, g.check("0:0:0:0:0:0:0:1", null, " " + TOKEN + " "));
        assertEquals(Decision.FORBIDDEN, g.check("127.0.0.1", null, "b".repeat(64)));
        assertEquals(Decision.FORBIDDEN, g.check("127.0.0.1", null, null));
        assertEquals(Decision.FORBIDDEN, g.check("10.0.0.5", null, TOKEN));
        assertEquals(Decision.FORBIDDEN, g.check("127.0.0.1", "203.0.113.9", TOKEN), "came through a proxy");
        assertEquals(Decision.FORBIDDEN, g.check("evil.example", null, TOKEN), "names are not resolved");
    }

    @Test
    void withoutAnAppTokenTheEndpointsDoNotExist() {
        assertEquals(Decision.NOT_FOUND, guard(true, "").check("127.0.0.1", null, ""));
        assertEquals(Decision.NOT_FOUND, guard(false, TOKEN).check("127.0.0.1", null, TOKEN));
        assertFalse(guard(true, "").tokenMatches(""));
    }

    @Test
    void stopCheckUsesTheFirstBusyGuardAndTreatsErrorsAsBusy() {
        StopGuard idle = Optional::empty;
        StopGuard indexing = () -> Optional.of("indexing (3 left)");
        StopGuard broken = () -> {
            throw new IllegalStateException("db closed");
        };
        assertTrue(StopCheck.evaluate(List.of()).ready());
        assertTrue(StopCheck.evaluate(List.of(idle, idle)).ready());
        StopCheck.Answer a = StopCheck.evaluate(List.of(idle, indexing, broken));
        assertFalse(a.ready());
        assertEquals("indexing (3 left)", a.reason());
        assertEquals("{\"ready\":false,\"reason\":\"indexing (3 left)\"}", a.json());
        StopCheck.Answer e = StopCheck.evaluate(List.of(broken));
        assertFalse(e.ready());
        assertTrue(e.reason().contains("db closed"), e.reason());
        assertEquals("{\"ready\":true}", StopCheck.evaluate(List.of(idle)).json());
        assertEquals(StopCheck.MAX_REASON + 1, StopCheck.evaluate(List.of(() -> Optional.of("x".repeat(500)))).reason().length());
    }
}
