package com.applauncher.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class UtilTest {

    // ── Durations ──

    @Test
    void durationsNeedASuffix() {
        assertEquals(Duration.ofMillis(500), Durations.parse("500ms"));
        assertEquals(Duration.ofSeconds(10), Durations.parse(" 10s "));
        assertEquals(Duration.ofMinutes(5), Durations.parse("5m"));
        assertEquals(Duration.ofHours(1), Durations.parse("1h"));
        assertThrows(IllegalArgumentException.class, () -> Durations.parse("300"));
        assertThrows(IllegalArgumentException.class, () -> Durations.parse("1.5s"));
        assertThrows(IllegalArgumentException.class, () -> Durations.parse("-1s"));
        assertEquals("2m", Durations.format(Duration.ofSeconds(120)));
        assertEquals("1500ms", Durations.format(Duration.ofMillis(1500)));
    }

    // ── ConfFile ──

    @Test
    void confFileKeepsBackslashesAndStripsSpacedComments(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("a.properties");
        Files.writeString(f, "\uFEFF# comment\nhome=C:\\apps\\rag   # where it lives\nurl=http://x/#frag\nempty=\n broken line\n=novalue\n");
        Map<String, String> m = ConfFile.readConfig(f);
        assertEquals("C:\\apps\\rag", m.get("home"));
        assertEquals("http://x/#frag", m.get("url"));
        assertEquals("", m.get("empty"));
        assertEquals(3, m.size());
    }

    @Test
    void stateFilesRoundTripWithoutCommentHandling(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("s.properties");
        Map<String, String> m = new LinkedHashMap<>();
        m.put("reason", "hook said: x #1");
        m.put("multi", "a\nb");
        ConfFile.write(f, m);
        Map<String, String> back = ConfFile.readState(f);
        assertEquals("hook said: x #1", back.get("reason"));
        assertEquals("a b", back.get("multi"));
        assertTrue(ConfFile.readState(dir.resolve("missing")).isEmpty());
    }

    @Test
    void envFileKeepsHashesInValuesAndUnquotes(@TempDir Path dir) throws Exception {
        Path f = dir.resolve(".env");
        Files.writeString(f, String.join("\n",
                "\uFEFF# a comment line",
                "PASSWORD=abc #1",
                "QUOTED=\"a #b\"",
                "SINGLE='x y'   # trailing note",
                "export EXPORTED=1",
                "PATHLIKE=C:\\data\\db",
                "EMPTY=",
                "OPEN=\"never closed",
                "  # indented comment",
                "not a pair",
                ""));
        Map<String, String> m = ConfFile.readEnvFile(f);
        assertEquals("abc #1", m.get("PASSWORD"));
        assertEquals("a #b", m.get("QUOTED"));
        assertEquals("x y", m.get("SINGLE"));
        assertEquals("1", m.get("EXPORTED"));
        assertEquals("C:\\data\\db", m.get("PATHLIKE"));
        assertEquals("", m.get("EMPTY"));
        assertEquals("\"never closed", m.get("OPEN"));
        assertEquals(7, m.size());
    }

    // ── Version ──

    @ParameterizedTest
    @CsvSource({"0.5.7,0.5.6", "0.5.6,0.5.6-SNAPSHOT", "1.0,0.9.9.9", "0.10.0,0.9.0", "1.0.0-rc2,1.0.0-rc1", "v2.0,1.9"})
    void versionOrder(String higher, String lower) {
        Version h = Version.parse(higher).orElseThrow();
        Version l = Version.parse(lower).orElseThrow();
        assertTrue(h.compareTo(l) > 0, higher + " > " + lower);
    }

    @ParameterizedTest
    @ValueSource(strings = {"7", "v7", "2026-11-16", "1.2.3.4.5", "abc", "", "1.2-", "1..2"})
    void notVersions(String s) {
        assertTrue(Version.parse(s).isEmpty(), s);
    }

    @Test
    void versionEqualityIgnoresTrailingZerosAndV() {
        assertEquals(Version.parse("1.0").orElseThrow(), Version.parse("v1.0.0").orElseThrow());
        assertEquals("1.0.0", Version.parse("v1.0.0").orElseThrow().toString());
        assertTrue(Version.isSafeFolderName("0.5.6-SNAPSHOT"));
        assertFalse(Version.isSafeFolderName("../0.5"));
        assertFalse(Version.isSafeFolderName("v0.5"));
    }

    // ── Json ──

    @Test
    void jsonRoundTrip() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", "a\"b\\c\n<t>");
        m.put("n", 42L);
        m.put("b", true);
        m.put("z", null);
        m.put("l", List.of(1L, "x"));
        String text = Json.write(m);
        assertFalse(text.contains("<"));
        assertEquals(m, Json.parse(text));
    }

    @Test
    void jsonParsesNumbersAndUnicode() {
        Map<String, Object> m = Json.parseObject("{\"a\": -1.5e2, \"b\": 12345678901234567890, \"c\": \"\\uac00\", \"d\": [ ], \"e\": {}}");
        assertEquals(new BigDecimal("-1.5e2"), m.get("a"));
        assertEquals(new BigDecimal("12345678901234567890"), m.get("b"));
        assertEquals("가", m.get("c"));
        assertEquals(List.of(), m.get("d"));
        assertEquals(Map.of(), m.get("e"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{\"a\":}", "[1,]", "{\"a\":1,}", "tru", "\"abc", "01", "1.", "{\"a\" 1}", "[1] x",
            "\"\\x\"", "\"\t\"", "{a:1}", "nul"})
    void jsonRejectsBrokenInput(String s) {
        assertThrows(Json.JsonException.class, () -> Json.parse(s));
    }

    @Test
    void jsonLimitsDepthAndSize() {
        String deep = "[".repeat(Json.MAX_DEPTH + 2) + "]".repeat(Json.MAX_DEPTH + 2);
        assertThrows(Json.JsonException.class, () -> Json.parse(deep));
        String big = "\"" + "a".repeat(Json.MAX_INPUT_CHARS) + "\"";
        assertThrows(Json.JsonException.class, () -> Json.parse(big));
        assertNull(Json.str(Map.of("a", 1L), "a"));
    }

    // ── Cron ──

    private static final ZoneId Z = ZoneId.of("Asia/Seoul");

    private static ZonedDateTime at(String iso) {
        return ZonedDateTime.parse(iso + "+09:00[Asia/Seoul]");
    }

    @ParameterizedTest
    @CsvSource({
            "0 9 * * *,      2026-12-09T08:59:30, 2026-12-09T09:00",
            "0 9 * * *,      2026-12-09T09:00:00, 2026-12-10T09:00",
            "*/15 * * * *,   2026-12-09T10:07:00, 2026-12-09T10:15",
            "30 2 1 * *,     2026-12-09T00:00:00, 2027-01-01T02:30",
            "0 0 * * 0,      2026-12-09T12:00:00, 2026-12-13T00:00",
            "0 0 * * 7,      2026-12-09T12:00:00, 2026-12-13T00:00",
            "0 8-10/2 * * 1-5, 2026-12-12T00:00:00, 2026-12-14T08:00",
            "0 0 29 2 *,     2026-12-09T00:00:00, 2028-02-29T00:00",
            "0 0 13 * 5,     2026-12-09T00:00:00, 2026-12-11T00:00",
    })
    void cronNextFire(String expr, String from, String expected) {
        assertEquals(at(expected + ":00"), Cron.parse(expr).next(at(from)).withZoneSameInstant(Z));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0 0 9 * * *", "* * *", "60 * * * *", "0 24 * * *", "0 0 0 * *", "0 0 * 13 *", "0 0 * * 8",
            "0 0 L * *", "0 0 ? * *", "5-1 * * * *", "*/0 * * * *", "1,,2 * * * *"})
    void cronRejects(String expr) {
        assertThrows(IllegalArgumentException.class, () -> Cron.parse(expr));
    }

    @Test
    void cronThatNeverFiresFailsLoudly() {
        assertThrows(IllegalStateException.class, () -> Cron.parse("0 0 30 2 *").next(at("2026-12-09T00:00:00")));
    }
}
