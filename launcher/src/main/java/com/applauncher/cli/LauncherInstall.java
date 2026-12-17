package com.applauncher.cli;

import com.applauncher.config.AppConfigParser;
import com.applauncher.config.ConfigException;
import com.applauncher.config.LauncherSettings;
import com.applauncher.util.Version;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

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

    /** 웹 관리 화면(DESIGN §9.7)의 앱 id 와 home(런처 home 기준) — 설치 ZIP 이 {@code console/versions/<v>/} 에 jar 를 넣는다. */
    static final String CONSOLE_ID = "console";
    static final String CONSOLE_JAR = "app-launcher-console-%s.jar";

    /** {@code apps/console.properties} 초안 — 이 PC 에서만 열린다({@code CONSOLE_LISTEN} 이 비어 있다). %s = 런처 home. */
    private static final String CONSOLE_CONFIG = """
            # Web console (docs/INSTALLATION.md section 10, DESIGN 9.7) - written by "launcher --install", which never replaces it.
            # As written it opens on this PC only: http://127.0.0.1:7080/
            # To open it to this PC's subnet, set CONSOLE_LISTEN to this PC's LAN address and allow port 7080 in the firewall.
            id=console
            home=console
            jar.name=app-launcher-console-{version}.jar
            java.opts=-Xmx256m -Dfile.encoding=UTF-8
            env.CONSOLE_LAUNCHER_HOME=%s
            # env.CONSOLE_LISTEN=192.168.0.10
            env.SERVER_PORT=7080
            start.on-launcher-start=true
            health.url=http://127.0.0.1:7080/internal/launcher/health
            shutdown.url=http://127.0.0.1:7080/internal/launcher/shutdown
            update.source=github
            update.github.repo=skax-sh-min/app-launcher
            update.github.asset=app-launcher-console-{version}.jar
            update.apply=manual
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
            installConsole(root, settings, out);
            return 0;
        } catch (IOException | ConfigException e) {
            out.println("install failed: " + e.getMessage());
            return 1;
        }
    }

    /**
     * 설치 ZIP 이 둔 웹 관리 화면을 앱 하나로 세운다 — {@code console/current.txt} 와 {@code apps/console.properties}. 둘 다 있으면 두고,
     * 콘솔 jar 가 없으면(런처 jar 만 받은 설치) 아무것도 만들지 않는다 — jar 없는 앱 설정은 시작할 때마다 실패만 남긴다.
     */
    static void installConsole(Path root, LauncherSettings settings, PrintStream out) throws IOException {
        Path consoleHome = root.resolve(CONSOLE_ID);
        Path pointer = consoleHome.resolve("current.txt");
        Path config = settings.appsDir().resolve(CONSOLE_ID + ".properties");
        if (!Files.exists(pointer)) {
            Optional<String> version = newestConsole(consoleHome.resolve("versions"));
            if (version.isEmpty()) {
                out.println("Web console: not in this installation (no console/versions/<version>/" + CONSOLE_JAR.formatted("<version>")
                        + ") - skipped");
                return;
            }
            try {
                Files.writeString(pointer, version.get() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) {
                // 그 사이 누가 만들었으면 그것을 쓴다
            }
            out.println("Web console: version " + version.get() + " (" + pointer + ")");
        }
        try {
            Files.writeString(config, CONSOLE_CONFIG.formatted(root.toString().replace('\\', '/')), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            out.println("Web console: " + config + " - opens on this PC only (http://127.0.0.1:7080/) until you set CONSOLE_LISTEN");
        } catch (FileAlreadyExistsException e) {
            out.println("Web console: keeping " + config);
        }
    }

    /** {@code versions/<v>/app-launcher-console-<v>.jar} 가 있는 가장 높은 버전. */
    private static Optional<String> newestConsole(Path versions) throws IOException {
        if (!Files.isDirectory(versions)) return Optional.empty();
        try (Stream<Path> dirs = Files.list(versions)) {
            // 폴더 이름으로 안전한 버전은 읽은 그대로 text() 가 된다
            return dirs.map(d -> d.getFileName().toString())
                    .filter(Version::isSafeFolderName)
                    .filter(v -> Files.isRegularFile(versions.resolve(v).resolve(CONSOLE_JAR.formatted(v))))
                    .flatMap(v -> Version.parse(v).stream())
                    .max(Comparator.naturalOrder())
                    .map(Version::text);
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
