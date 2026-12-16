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
                "stop-check.url", "http://127.0.0.1:8080/internal/stop-check",
                "stop-check.timeout", "0",
                "backup.paths", "${env.DATA_DIR}/memory.db, ${env.DATA_DIR}/converted",
                "hook.rollback", "cmd:echo rolled back ${version}"));
        assertTrue(c.updatable());
        assertEquals(List.of("-Xmx2g", "-Dx=a b"), c.run().javaOpts());
        assertEquals(Path.of("/apps/rag-agent").toAbsolutePath().toString().replace('\\', '/') + "/data", c.run().env().get("DATA_DIR"));
        assertEquals("rag-agent-{version}.jar", c.update().githubAsset());
        assertEquals(List.of("chroma", "embed"), c.deps().dependsOn());
        assertEquals(OnDependencyFailure.RESTART, c.deps().onFailure());
        assertEquals("echo rolled back ${version}", c.hooks().rollback().command());
        assertEquals(UpdateSource.GITHUB, c.update().source());
        assertEquals("http://127.0.0.1:8080/internal/stop-check", c.stopCheck().url().toString());
        assertTrue(c.stopCheck().unlimited());
        assertEquals(Duration.ofSeconds(10), c.stopCheck().interval());
        Path home = Path.of("/apps/rag-agent").toAbsolutePath();
        assertEquals(List.of(home.resolve("data/memory.db"), home.resolve("data/converted")), c.backup().paths());
        assertEquals(home.resolve(".launcher/backups"), c.backup().dir());
        assertEquals(3, c.backup().keep());
    }

    @Test
    void combinationRules() {
        assertTrue(problems(app("a", "jar.path", "a.jar", "update.source", "folder", "update.folder.path", "in",
                "health.url", "http://localhost:1/h")).contains("jar.path cannot be used"));
        assertTrue(problems(app("a", "update.source", "folder", "update.folder.path", "in")).contains("health.url is required"));
        assertTrue(problems(app("a", "hook.pre-update", "http:POST http://localhost/x")).contains("were removed"));
        assertTrue(problems(app("a", "hook.rollback", "builtin:restore-sqlite db=x")).contains("were removed"));
        assertTrue(problems(app("a", "backup.paths", "${env.NOPE}/x")).contains("${env.NOPE}"));
        assertTrue(problems(app("a", "env.X", "${env.Y}")).contains("cannot be used inside env.*"));
        assertTrue(problems(app("a", "update.source", "github", "update.github.repo", "nope", "health.url", "http://l/h"))
                .contains("owner/name"));
        assertTrue(problems(app("a", "update.source", "github", "update.github.repo", "o/r", "health.url", "http://l/h",
                "update.github.api-base", "http://example.com")).contains("api-base"));
    }

    @Test
    void backupPathsAreACommaSeparatedList() {
        Path home = Path.of("/apps/a").toAbsolutePath();
        Path ext = Path.of("/shared/index").toAbsolutePath();
        AppConfig c = parse(app("a", "backup.paths", " data/app.db ,, data/conv/ , data/app.db, " + ext + " ,", "backup.keep", "5"));
        assertEquals(List.of(home.resolve("data/app.db"), home.resolve("data/conv"), ext), c.backup().paths());
        assertEquals(5, c.backup().keep());
        assertTrue(c.backup().enabled());

        AppConfig none = parse(app("a"));
        assertFalse(none.backup().enabled());
        assertEquals(Duration.ofMinutes(30), none.stopCheck().timeout());
        assertNull(none.stopCheck().url());
    }

    @Test
    void backupPathsMayNotOverlapTheLaunchersFoldersOrEachOther() {
        assertTrue(problems(app("a", "backup.paths", "versions")).contains("overlaps versions/"));
        assertTrue(problems(app("a", "backup.paths", ".launcher/x")).contains("overlaps .launcher/"));
        assertTrue(problems(app("a", "backup.paths", "logs")).contains("overlaps logs/"));
        assertTrue(problems(app("a", "backup.paths", ".")).contains("overlaps"), "the whole home contains versions/");
        assertTrue(problems(app("a", "backup.paths", "data, data/app.db")).contains("entries overlap"));
        assertTrue(problems(app("a", "backup.paths", "data", "backup.dir", "data/bk")).contains("overlaps backup.dir"));
        parse(app("a", "backup.paths", "data", "backup.dir", "../backups-a"));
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
        assertEquals("scripts/x.cmd arg", HookSpec.parse(" cmd: scripts/x.cmd arg ").command());
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("cmd:  "));
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("http:POST http://x"));
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("builtin:restore-sqlite"));
        assertThrows(IllegalArgumentException.class, () -> HookSpec.parse("shell:ls"));
        assertNull(HookSpec.parse("  "));
        assertEquals("a-1-", HookSpec.resolve("a-${v}-${missing}", Map.of("v", "1")));
    }

    @Test
    void urlsThatCarryTheAppTokenMustPointToThisMachine() {
        assertTrue(problems(app("a", "jar.path", "a.jar", "shutdown.url", "http://10.0.0.5:8080/shutdown"))
                .contains("shutdown.url must point to this machine"));
        assertTrue(problems(app("a", "jar.path", "a.jar", "stop-check.url", "http://app.example.com/stop-check"))
                .contains("stop-check.url must point to this machine"));
        assertTrue(problems(app("a", "jar.path", "a.jar", "shutdown.url", "http://cafe:8080/shutdown"))
                .contains("shutdown.url must point to this machine"), "a host name made of hex letters is still a name");
        for (String host : List.of("127.0.0.1", "localhost", "[::1]")) {
            AppConfig c = parse(app("a", "jar.path", "a.jar", "shutdown.url", "http://" + host + ":8080/shutdown"));
            assertEquals(host, c.shutdown().url().getHost());
        }
        // health.url carries no token — another machine is allowed
        assertEquals("10.0.0.5", parse(app("a", "jar.path", "a.jar", "health.url", "http://10.0.0.5/health")).health().url().getHost());
        assertTrue(AppConfigParser.isLoopback("127.0.0.1"));
        assertFalse(AppConfigParser.isLoopback("10.0.0.1"));
        assertFalse(AppConfigParser.isLoopback("dead.beef"));
    }
}
