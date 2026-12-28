package com.applauncher.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppConfig.OnDown;
import com.applauncher.config.AppConfig.Origin;
import com.applauncher.util.Networks;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 자동 등록 설정 키 — {@code origin} · {@code approved} · {@code on-down} · {@code run.type=remote} · {@code monitor.*} (DESIGN §4, §9.6). */
class RegistrationConfigTest {

    private static final Path LH = Path.of("/launcher").toAbsolutePath();
    /** 시험의 "이 PC" 와 "같은 서브넷" — 10.9.0.1 이 이 PC, 10.9.0.0/16 이 서브넷. */
    private static final Networks.View TEST_NET = a -> {
        String s = a.getHostAddress();
        if (a.isLoopbackAddress() || s.equals("10.9.0.1")) return Networks.Where.THIS_MACHINE;
        return s.startsWith("10.9.") ? Networks.Where.SAME_SUBNET : Networks.Where.OTHER;
    };

    @TempDir
    Path tmp;

    @BeforeEach
    void net() {
        Networks.useForTests(TEST_NET);
    }

    @AfterEach
    void resetNet() {
        Networks.useForTests(null);
    }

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

    private static Map<String, String> remote(String id, String... kv) {
        Map<String, String> m = app(id, "origin", "registered", "run.type", "remote", "remote.host", "10.9.0.20",
                "remote.home", "C:/apps/" + id, "health.url", "http://10.9.0.20:8090/health",
                "shutdown.url", "http://10.9.0.20:8090/shutdown");
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void handWrittenAppsKeepTheirDefaults() {
        AppConfig c = parse(app("a", "jar.path", "a.jar"));
        assertEquals(Origin.CONFIG, c.registration().origin());
        assertTrue(c.registration().approved());
        assertEquals(OnDown.RESTART, c.registration().onDown());
        assertFalse(c.remote());
        assertTrue(c.launchable());
        assertEquals(Duration.ofSeconds(10), c.health().interval());
    }

    @Test
    void registeredAppsTakeTheMonitorDefaults() {
        AppConfig c = parse(app("a", "origin", "registered", "approved", "false", "jar.path", "a.jar"));
        assertEquals(OnDown.PAUSE, c.registration().onDown());
        assertFalse(c.registration().approved());
        assertFalse(c.launchable());
        assertFalse(c.run().startOnLauncherStart(), "registered apps are started outside the launcher");
        assertEquals(Duration.ofMinutes(10), c.health().interval());
        assertEquals(3, c.health().failureThreshold());

        Map<String, String> gh = app("b", "origin", "registered", "health.url", "http://127.0.0.1:1/h", "update.source", "github",
                "update.github.repo", "o/b");
        assertEquals(Duration.ofHours(1), parse(gh).update().check().interval());

        MonitorDefaults custom = new MonitorDefaults(Duration.ofMinutes(2), 5, "interval:30m");
        AppConfig d = AppConfigParser.parse(gh, "b", LH, custom).config();
        assertEquals(Duration.ofMinutes(2), d.health().interval());
        assertEquals(5, d.health().failureThreshold());
        assertEquals(Duration.ofMinutes(30), d.update().check().interval());

        // 앱 설정에 적으면 그 값이 이긴다
        gh.put("health.interval", "30s");
        gh.put("update.check", "manual");
        AppConfig e = AppConfigParser.parse(gh, "b", LH, custom).config();
        assertEquals(Duration.ofSeconds(30), e.health().interval());
        assertEquals("manual", e.update().check().kind());
    }

    @Test
    void remoteAppsParseWithoutAnythingToRun() {
        AppConfig c = parse(remote("r", "update.source", "github", "update.github.repo", "o/r"));
        assertTrue(c.remote());
        assertFalse(c.launchable());
        assertEquals("10.9.0.20", c.registration().remoteHost());
        assertEquals("C:/apps/r", c.registration().remoteHome());
        assertEquals(OnDown.PAUSE, c.registration().onDown());
        assertEquals("10.9.0.20", c.shutdown().url().getHost());
        assertNull(c.stopCheck().url());
        assertTrue(c.updatable(), "updates are checked (not applied) for a remote app without versions/");
    }

    @Test
    void remoteAppsRejectWhatOnlyALocalAppCanUse() {
        assertTrue(problems(remote("r", "jar.path", "r.jar")).contains("jar.path cannot be used with run.type=remote"));
        assertTrue(problems(remote("r", "env.PORT", "1")).contains("env.PORT cannot be used"));
        assertTrue(problems(remote("r", "backup.paths", "data")).contains("backup.paths cannot be used"));
        assertTrue(problems(remote("r", "on-down", "restart")).contains("on-down=restart cannot be used"));
        assertTrue(problems(remote("r", "update.source", "github", "update.github.repo", "o/r", "update.apply", "auto"))
                .contains("update.apply=auto cannot be used"));
        Map<String, String> noHealth = remote("r");
        noHealth.remove("health.url");
        assertTrue(problems(noHealth).contains("health.url is required when run.type=remote"));
    }

    @Test
    void remoteHostMustBeAnotherPcInTheSubnet() {
        assertTrue(problems(remote("r", "remote.host", "10.9.0.1")).contains("remote.host is this machine"));
        assertTrue(problems(remote("r", "remote.host", "192.168.77.5")).contains("must be in a subnet"));
        assertTrue(problems(remote("r", "remote.host", "app.example.com")).contains("must be an IP address"));
        assertTrue(problems(remote("r", "shutdown.url", "http://10.9.0.21:8090/shutdown")).contains("shutdown.url must point to remote.host"));
        assertTrue(problems(remote("r", "health.url", "http://10.9.0.21:8090/health")).contains("health.url must point to remote.host"));
        assertTrue(problems(remote("r", "run.type", "ssh")).contains("run.type must be java-jar or remote"));
    }

    @Test
    void launcherTickDefaultsToOneSecondButCanBeOverridden() throws IOException {
        assertEquals(Duration.ofSeconds(1), LauncherSettings.load(tmp).tick());
        Files.writeString(tmp.resolve("launcher.properties"), "tick=10ms\n");
        assertEquals(Duration.ofMillis(10), LauncherSettings.load(tmp).tick());
        Files.writeString(tmp.resolve("launcher.properties"), "tick=9ms\n");
        assertTrue(assertThrows(ConfigException.class, () -> LauncherSettings.load(tmp))
                .problems().stream().anyMatch(problem -> problem.contains("tick:")));
    }

    @Test
    void launcherSettingsHaveRegistrationDefaults() throws IOException {
        LauncherSettings s = LauncherSettings.load(tmp);
        assertTrue(s.registerEnabled());
        assertFalse(s.registerRemote(), "registration from other PCs is off unless turned on");
        assertEquals(MonitorDefaults.DEFAULT, s.monitor());

        Files.writeString(tmp.resolve("launcher.properties"), "register.remote=true\nmonitor.interval=1m\nmonitor.failure-threshold=5\n"
                + "monitor.update-check=cron:0 9 * * *\n");
        LauncherSettings t = LauncherSettings.load(tmp);
        assertTrue(t.registerRemote());
        assertEquals(new MonitorDefaults(Duration.ofMinutes(1), 5, "cron:0 9 * * *"), t.monitor());

        Files.writeString(tmp.resolve("launcher.properties"), "register.enabled=maybe\nmonitor.interval=0s\nmonitor.failure-threshold=0\n"
                + "monitor.update-check=hourly\n");
        String p = String.join("|", assertThrows(ConfigException.class, () -> LauncherSettings.load(tmp)).problems());
        for (String key : List.of("register.enabled", "monitor.interval", "monitor.failure-threshold", "monitor.update-check")) {
            assertTrue(p.contains(key), p);
        }
    }

    private static boolean in(String net, String a, int prefix) throws Exception {
        return Networks.inPrefix(InetAddress.getByName(net), InetAddress.getByName(a), prefix);
    }

    @Test
    void networksReadLiteralsOnlyAndCompareSubnets() throws Exception {
        assertTrue(Networks.literal("app.example.com").isEmpty());
        assertTrue(Networks.literal("cafe").isEmpty());
        assertEquals(InetAddress.getByName("::1"), Networks.literal("[::1]").orElseThrow());
        assertTrue(Networks.literal("10.0.0.300").isEmpty(), "out of range - would otherwise be looked up as a name");
        assertTrue(in("192.168.1.10", "192.168.1.200", 24));
        assertFalse(in("192.168.1.10", "192.168.2.200", 24));
        assertTrue(in("10.1.2.3", "10.1.130.4", 16));
        assertTrue(in("10.1.2.3", "10.1.3.4", 23));
        assertFalse(in("10.1.2.3", "10.1.4.4", 23));
        assertFalse(in("10.1.2.3", "10.1.2.4", 0), "a /0 is not a subnet");
        Networks.useForTests(null);
        assertEquals(Networks.Where.THIS_MACHINE, Networks.classify("127.0.0.1"));
        assertEquals(Networks.Where.OTHER, Networks.classify("8.8.8.8"));
    }
}
