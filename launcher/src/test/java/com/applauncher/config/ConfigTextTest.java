package com.applauncher.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.util.ConfFile;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 설정 API 의 줄 단위 고치기와 그래프 검증 — DESIGN §9.7. */
class ConfigTextTest {

    private static Map<String, String> set(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void keepsCommentsOrderAndUnknownKeysAndChangesOnlyTheValue() {
        String text = """
                # my app
                id=app
                home=C:/apps/app

                java.opts = -Xmx2g   # memory for the index
                x-note=keep me
                health.interval=10s
                """;
        String out = ConfigText.edit(text, set("java.opts", "-Xmx3g", "restart.delay", "2s"), List.of("health.interval"));
        assertEquals("""
                # my app
                id=app
                home=C:/apps/app

                java.opts = -Xmx3g   # memory for the index
                x-note=keep me
                restart.delay=2s
                """, out);
        assertEquals("-Xmx3g", ConfFile.parseConfig(out).get("java.opts"));
    }

    @Test
    void theLastOfRepeatedKeysIsChangedAndTheOthersGo() {
        String out = ConfigText.edit("a=1\nb=x\na=2\n", set("a", "3"), List.of());
        assertEquals("b=x\na=3\n", out);
        assertEquals("b=x\n", ConfigText.edit("a=1\nb=x\na=2\n", Map.of(), List.of("a")));
    }

    @Test
    void appendsAfterTheLastLineNotAfterTrailingBlankLinesAndKeepsCrlf() {
        assertEquals("a=1\r\nb=2\r\n\r\n", ConfigText.edit("a=1\r\n\r\n", set("b", "2"), List.of()));
        assertEquals("a=1\nb=2\n", ConfigText.edit("\uFEFFa=1", set("b", "2"), List.of()), "BOM dropped, newline at the end");
    }

    @Test
    void anEmptyValueWithACommentKeepsTheComment() {
        assertEquals("k= v # note\n", ConfigText.edit("k= # note\n", set("k", "v"), List.of()));
    }

    @Test
    void refusesValuesThatWouldBeReadDifferently() {
        assertNotNull(ConfigText.valueProblem("a #b"));
        assertNotNull(ConfigText.valueProblem("#b"));
        assertNotNull(ConfigText.valueProblem("a\nb"));
        assertNull(ConfigText.valueProblem("http://x/y#frag"));
        assertNull(ConfigText.valueProblem("-Xmx2g -Dfile.encoding=UTF-8"));
    }

    @Test
    void keyProperties() {
        assertTrue(ConfigKeys.settable("env.DB_URL"));
        assertTrue(!ConfigKeys.settable("env.bad-name"));
        assertTrue(!ConfigKeys.settable("approved"));
        assertTrue(!ConfigKeys.settable("x-note"));
        assertEquals("next-start", ConfigKeys.applies("java.opts"));
        assertEquals("next-start", ConfigKeys.applies("env.A"));
        assertEquals("next-update", ConfigKeys.applies("backup.paths"));
        assertEquals("now", ConfigKeys.applies("health.interval"));
    }

    @Test
    void effectiveValuesNameTheirSource() {
        Map<String, String> raw = set("id", "app", "home", "apps/app", "origin", "registered", "approved", "false",
                "java.opts", "-Xmx1g", "env.A", "1");
        AppConfigParser.Checked c = AppConfigParser.check(raw, "app", Path.of("/l"), MonitorDefaults.DEFAULT);
        assertTrue(c.errors().isEmpty(), String.valueOf(c.errors()));
        assertEquals(new AppConfigParser.Effective("-Xmx1g", "file"), c.effective().get("java.opts"));
        assertEquals(new AppConfigParser.Effective("5s", "default"), c.effective().get("restart.delay"));
        assertEquals("monitor", c.effective().get("health.interval").from(), "registered apps take monitor.*");
        assertEquals(new AppConfigParser.Effective("1", "file"), c.effective().get("env.A"));
        assertNull(c.effective().get("health.url").value());
    }

    // ── 그래프 ──

    private static Map<String, String> app(String id, String... kv) {
        Map<String, String> m = set("id", id, "home", "apps/" + id);
        m.putAll(set(kv));
        return m;
    }

    private static AppConfig parse(Map<String, String> raw) {
        return AppConfigParser.parse(raw, raw.get("id"), Path.of("/l")).config();
    }

    @Test
    void replaceChecksTheGraphLikeTheStartDoes() {
        Map<String, Map<String, String>> raw = new LinkedHashMap<>();
        raw.put("a", app("a"));
        raw.put("b", app("b", "depends-on", "a"));
        raw.put("c", app("c", "depends-on", "nope"));
        AppSet set = AppSet.of(raw, Path.of("/l"));
        assertTrue(set.errors().containsKey("c"));

        ConfigException cycle = assertThrows(ConfigException.class, () -> set.replace(parse(app("a", "depends-on", "b")), List.of()));
        assertTrue(cycle.getMessage().contains("cycle"), cycle.getMessage());
        assertThrows(ConfigException.class, () -> set.replace(parse(app("a", "depends-on", "c")), List.of()), "c has an error");
        assertThrows(ConfigException.class, () -> set.replace(parse(set("id", "a", "home", "apps/b")), List.of()), "home taken");

        AppSet fixed = set.replace(parse(app("c", "depends-on", "b")), List.of());
        assertEquals(List.of("a", "b", "c"), List.copyOf(fixed.apps().keySet()), "start order");
        assertTrue(fixed.errors().isEmpty());
        assertEquals(List.of("c"), List.copyOf(fixed.requiredBy("b")));
        assertTrue(set.errors().containsKey("c"), "the old set is unchanged");
    }
}
