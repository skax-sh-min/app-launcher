package com.applauncher.cli;

import com.applauncher.config.AppConfigParser;
import com.applauncher.config.ConfigException;
import com.applauncher.config.LauncherSettings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Install-time commands used by the launcher wrappers. */
public final class LauncherInstall {

    private static final String DEFAULT_SETTINGS = """
            api.bind=127.0.0.1
            api.port=7070
            api.token-file=launcher.token
            apps.dir=apps
            log.dir=logs
            log.keep-days=30
            on-shutdown=leave-running
            register.enabled=true
            register.remote=false
            """;

    private LauncherInstall() {
    }

    /** Creates the standard launcher-home layout without replacing existing settings. */
    public static int install(Path home, PrintStream out) {
        Path root = home.toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
            Path settingsFile = root.resolve("launcher.properties");
            try {
                Files.writeString(settingsFile, DEFAULT_SETTINGS, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) {
                // Keep the operator's existing configuration.
            }
            LauncherSettings settings = LauncherSettings.load(root);
            Files.createDirectories(settings.appsDir());
            Files.createDirectories(settings.logDir());
            out.println("Launcher home installed: " + root);
            out.println("App configurations: " + settings.appsDir());
            return 0;
        } catch (IOException | ConfigException e) {
            out.println("install failed: " + e.getMessage());
            return 1;
        }
    }

    /** Prompts for an app id and port, then writes a starter app configuration. */
    public static int addApp(Path home, BufferedReader in, PrintStream out) {
        try {
            LauncherSettings settings = LauncherSettings.load(home.toAbsolutePath().normalize());
            String id = prompt(in, out, "App ID (lowercase letters, digits, hyphens): ");
            if (id == null) {
                out.println("add-app cancelled: no app ID was entered");
                return 1;
            }
            id = id.strip();
            if (!AppConfigParser.ID.matcher(id).matches()) {
                out.println("invalid app ID: use [a-z0-9][a-z0-9-]{0,39}");
                return 2;
            }

            String portText = prompt(in, out, "App port (1-65535): ");
            if (portText == null) {
                out.println("add-app cancelled: no port was entered");
                return 1;
            }
            int port;
            try {
                port = Integer.parseInt(portText.strip());
            } catch (NumberFormatException e) {
                out.println("invalid app port: enter a number from 1 to 65535");
                return 2;
            }
            if (port < 1 || port > 65535) {
                out.println("invalid app port: enter a number from 1 to 65535");
                return 2;
            }

            Path appsDir = settings.appsDir();
            Files.createDirectories(appsDir);
            Path config = appsDir.resolve(id + ".properties");
            String content = """
                    id=%s
                    home=./%s
                    jar.path=%s.jar
                    env.SERVER_PORT=%d
                    health.url=http://127.0.0.1:%d/health
                    """.formatted(id, id, id, port, port);
            try {
                Files.writeString(config, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) {
                out.println("app configuration already exists: " + config.toAbsolutePath().normalize());
                return 1;
            }
            out.println(config.toAbsolutePath().normalize());
            return 0;
        } catch (IOException | ConfigException e) {
            out.println("add-app failed: " + e.getMessage());
            return 1;
        }
    }

    private static String prompt(BufferedReader in, PrintStream out, String message) throws IOException {
        out.print(message);
        out.flush();
        return in.readLine();
    }
}
