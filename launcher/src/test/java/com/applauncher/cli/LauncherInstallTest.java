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
}
