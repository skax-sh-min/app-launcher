package com.applauncher.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppConfig.OnDependencyFailure;
import com.applauncher.config.AppConfig.UpdateSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class ConfigTest {

    private static final Path LH = Path.of("/launcher").toAbsolutePath();

    private static Map<String, String> app(String id, String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("home", "/apps/" + id);
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static AppConfig parse(Map<String, String> m) {
        return AppConfigParser.parse(m, m.get("id"), LH).config();
    }

    private static String problems(Map<String, String> m) {
        return String.join("|", assertThrows(ConfigException.class, () -> parse(m)).problems());
    }

    @Test
    void minimalRunOnlyAppUsesDefaults() {
        AppConfig c = parse(app("tool", "jar.path", "tool.jar"));
        assertFalse(c.updatable());
        assertTrue(c.fixedJar());
        assertEquals(Path.of("/apps/tool/tool.jar").toAbsolutePath(), c.run().jarPath());
        assertNull(c.health().url());
        assertEquals(Duration.ofSeconds(5), c.health().readyDelay());
        assertEquals(5, c.restart().crashLimit());
        assertEquals(OnDependencyFailure.IGNORE, c.deps().onFailure());
        assertEquals("manual", c.update().check().kind());
    }

    @Test
    void fullUpdatableAppParses() {
        AppConfig c = parse(app("rag-agent",
                "java.opts", "-Xmx2g \"-Dx=a b\"",
                "env.SERVER_PORT", "8080",
                "env.DATA_DIR", "${home}/data",
                "health.url", "http://127.0.0.1:8080/api/v1/health",
                "update.source", "github",
                "update.github.repo", "owner/RAG-Agent",
                "update.check", "cron:0 9 * * *",
                "depends-on", "chroma, embed",
                "depends-on.on-failure", "restart",
                "hook.pre-update", "http:POST http://127.0.0.1:8080/internal/update/prepare",
                "hook.rollback", "builtin:restore-sqlite db=${home}/data/memory.db backup=${pre-update.dbBackup}"));
        assertTrue(c.updatable());
        assertEquals(List.of("-Xmx2g", "-Dx=a b"), c.run().javaOpts());
        assertEquals(Path.of("/apps/rag-agent").toAbsolutePath().toString().replace('\\', '/') + "/data", c.run().env().get("DATA_DIR"));
        assertEquals("rag-agent-{version}.jar", c.update().githubAsset());
        assertEquals(List.of("chroma", "embed"), c.deps().dependsOn());
        assertEquals(OnDependencyFailure.RESTART, c.deps().onFailure());
        assertEquals(HookSpec.Kind.BUILTIN, c.hooks().rollback().kind());
        assertEquals("${pre-update.dbBackup}", c.hooks().rollback().params().get("backup"));
        assertEquals(UpdateSource.GITHUB, c.update().source());
    }

    @Test
    void combinationRules() {
        assertTrue(problems(app("a", "jar.path", "a.jar", "update.source", "folder", "update.folder.path", "in",
                "health.url", "http://localhost:1/h")).contains("jar.path cannot be used"));
        assertTrue(problems(app("a", "update.source", "folder", "update.folder.path", "in")).contains("health.url is required"));
        assertTrue(problems(app("a", "hook.rollback", "http:POST http://localhost/x")).contains("hook.rollback cannot be http"));
        assertTrue(problems(app("a", "update.source", "github", "update.github.repo", "nope", "health.url", "http://l/h"))
                .contains("owner/name"));
        assertTrue(problems(app("a", "update.source", "github", "update.github.repo", "o/r", "health.url", "http://l/h",
                "update.github.api-base", "http://example.com")).contains("api-base"));
    }

    @Test
    void valueErrorsAreCollected() {
        String p = problems(app("a", "health.interval", "10", "restart.crash-limit", "x", "enabled", "maybe",
                "health.on-failure", "panic", "update.check", "cron:0 0 9 * * *"));
        assertTrue(p.contains("health.interval"), p);
        assertTrue(p.contains("restart.crash-limit"), p);
        assertTrue(p.contains("enabled"), p);
        assertTrue(p.contains("health.on-failure"), p);
    }

    @Test
    void idMustMatchFileName() {
        assertThrows(ConfigException.class, () -> AppConfigParser.parse(app("a"), "b", LH));
        assertThrows(ConfigException.class, () -> AppConfigParser.parse(app("Bad_Id"), "Bad_Id", LH));
        assertTrue(problems(app("a", "depends-on", "a")).contains("itself"));
    }

    @Test
    void unknownKeysWarn() {
        var parsed = AppConfigParser.parse(app("a", "helth.url", "x"), "a", LH);
        assertEquals(1, parsed.warnings().size());
    }

    @Test
    void graphKeepsUnrelatedAppsWhenOthersBreak() {
        Map<String, Map<String, String>> raw = new TreeMap<>();
        raw.put("db", app("db"));
        raw.put("web", app("web", "depends-on", "db"));
        raw.put("x", app("x", "depends-on", "y"));
        raw.put("y", app("y", "depends-on", "x"));
        raw.put("z", app("z", "depends-on", "x"));          // 순환에 기대는 앱
        raw.put("lost", app("lost", "depends-on", "ghost"));
        raw.put("broken", app("broken", "restart.delay", "5"));
        raw.put("needs-broken", app("needs-broken", "depends-on", "broken"));
        raw.put("solo", app("solo"));
        AppSet set = AppSet.of(raw, LH);
        assertEquals(List.of("db", "solo", "web"), List.copyOf(set.apps().keySet()));
        assertTrue(set.errors().get("x").contains("cycle"));
        assertTrue(set.errors().get("y").contains("cycle"));
        assertTrue(set.errors().get("z").contains("configuration error"));
        assertTrue(set.errors().get("lost").contains("ghost"));
        assertTrue(set.errors().get("needs-broken").contains("broken"));
    }

    @Test
    void sharedHomeRejectsBoth() {
        Map<String, Map<String, String>> raw = new TreeMap<>();
        raw.put("a", app("a"));
        Map<String, String> b = app("b");
        b.put("home", "/apps/a");
        raw.put("b", b);
        AppSet set = AppSet.of(raw, LH);
        assertTrue(set.apps().isEmpty());
        assertEquals(2, set.errors().size());
    }

    @Test
    void transitiveQueries() {
        Map<String, Map<String, String>> raw = new TreeMap<>();
        raw.put("a", app("a"));
        raw.put("b", app("b", "depends-on", "a"));
        raw.put("c", app("c", "depends-on", "b"));
        raw.put("d", app("d", "depends-on", "a"));
        AppSet set = AppSet.of(raw, LH);
        assertEquals(List.of("a", "b"), set.allDependencies("c"));
        assertEquals(List.of("b", "c", "d"), set.allDependents("a"));
        assertEquals(List.of("a", "b", "c", "d"), List.copyOf(set.apps().keySet()));
    }

    @Test
    void hookSpecs() {
        assertEquals("GET", HookSpec.parse("http:get http://x/y").method());
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("http:POST ftp://x"));
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("builtin:nope"));
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("shell:ls"));
        assertNull(HookSpec.parse("  "));
        assertEquals("a-1-", HookSpec.resolve("a-${v}-${missing}", Map.of("v", "1")));
    }
}
