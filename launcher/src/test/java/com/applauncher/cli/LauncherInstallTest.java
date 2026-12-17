package com.applauncher.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppSet;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LauncherInstallTest {

    @TempDir
    Path home;

    @Test
    void installCreatesDefaultLayoutAndPreservesExistingSettings() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

        assertEquals(0, LauncherInstall.install(home, out));
        Path settings = home.resolve("launcher.properties");
        String initial = Files.readString(settings);
        assertTrue(Files.isDirectory(home.resolve("apps")));
        assertTrue(Files.isDirectory(home.resolve("logs")));
        assertFalse(Files.exists(home.resolve("launcher.token")));
        assertTrue(initial.contains("api.port=7070"));

        Files.writeString(settings, "api.port=8123\n");
        assertEquals(0, LauncherInstall.install(home, out));
        assertEquals("api.port=8123\n", Files.readString(settings));
    }

    @Test
    void addAppCreatesConfigInConfiguredAppsDirectory() throws Exception {
        Files.writeString(home.resolve("launcher.properties"), "apps.dir=registered\n");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new StringReader("demo-app\n8123\n"));

        assertEquals(0, LauncherInstall.addApp(home, in, out));
        Path config = home.resolve("registered/demo-app.properties");
        String text = Files.readString(config);
        assertTrue(text.contains("id=demo-app"));
        assertTrue(text.contains("home=./demo-app"));
        assertTrue(text.contains("jar.path=demo-app.jar"));
        assertTrue(text.contains("env.SERVER_PORT=8123"));
        assertTrue(text.contains("health.url=http://127.0.0.1:8123/health"));
        assertTrue(AppSet.load(home.resolve("registered"), home).errors().isEmpty());
        assertTrue(bytes.toString(StandardCharsets.UTF_8).contains(config.toAbsolutePath().normalize().toString()));
    }

    @Test
    void addAppRejectsInvalidIdAndDoesNotOverwriteExistingConfig() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

        assertEquals(2, LauncherInstall.addApp(home, new BufferedReader(new StringReader("Bad ID\n")), out));
        assertFalse(Files.exists(home.resolve("apps/Bad ID.properties")));

        Path existing = home.resolve("apps/demo-app.properties");
        Files.createDirectories(existing.getParent());
        Files.writeString(existing, "id=keep-me\n");
        assertEquals(1, LauncherInstall.addApp(home, new BufferedReader(new StringReader("demo-app\n8123\n")), out));
        assertEquals("id=keep-me\n", Files.readString(existing));
    }

    @Test
    void installSetsUpTheConsoleFromTheZipLayout() throws Exception {
        consoleJar("0.9.0");
        consoleJar("0.10.0");                                                  // by number, not by name
        consoleJar("0.10.0-SNAPSHOT");                                         // a release is newer than its snapshot
        Files.createDirectories(home.resolve("console/versions/0.12.0"));      // a folder without its jar is not a version
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

        assertEquals(0, LauncherInstall.install(home, out));

        assertEquals("0.10.0\n", Files.readString(home.resolve("console/current.txt")));
        Path config = home.resolve("apps/console.properties");
        String text = Files.readString(config);
        assertTrue(text.contains("id=console"));
        assertTrue(text.contains("home=console"));
        assertTrue(text.contains("env.CONSOLE_LAUNCHER_HOME=" + home.toAbsolutePath().normalize().toString().replace('\\', '/')));
        assertTrue(text.contains("# env.CONSOLE_LISTEN="), "opens on this PC only until the operator sets an address");
        AppSet apps = AppSet.load(home.resolve("apps"), home);
        assertTrue(apps.errors().isEmpty(), () -> apps.errors().toString());
        assertEquals(1, apps.apps().size());
        assertEquals(home.resolve("console").toAbsolutePath().normalize(), apps.apps().get("console").home());

        // the next install keeps what the operator has
        Files.writeString(config, "id=console\n");
        Files.writeString(home.resolve("console/current.txt"), "0.2.0\n");
        consoleJar("0.13.0");
        assertEquals(0, LauncherInstall.install(home, out));
        assertEquals("id=console\n", Files.readString(config));
        assertEquals("0.2.0\n", Files.readString(home.resolve("console/current.txt")));
    }

    @Test
    void installWithoutTheConsoleJarLeavesTheConsoleOut() throws Exception {
        Files.createDirectories(home.resolve("console/versions/0.2.0"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

        assertEquals(0, LauncherInstall.install(home, out));

        assertFalse(Files.exists(home.resolve("apps/console.properties")));
        assertFalse(Files.exists(home.resolve("console/current.txt")));
        assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("Web console: not in this installation"));
    }

    private void consoleJar(String version) throws Exception {
        Path dir = Files.createDirectories(home.resolve("console/versions/" + version));
        Files.writeString(dir.resolve("app-launcher-console-" + version + ".jar"), "jar");
    }
}
