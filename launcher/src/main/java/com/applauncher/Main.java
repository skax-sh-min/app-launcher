package com.applauncher;

import com.applauncher.cli.Ctl;
import com.applauncher.cli.LauncherInstall;
import com.applauncher.config.AppSet;
import com.applauncher.config.ConfigException;
import com.applauncher.config.LauncherSettings;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;

/** 진입점 — {@code --run} · {@code --install} · {@code --add-app} · {@code --ctl ...} · {@code --validate} · {@code --version}. */
public final class Main {

    static final String USAGE = String.join("\n",
            "app-launcher - runs registered apps, checks their liveness and applies updates.",
            "",
            "  java -jar app-launcher.jar --run [--home DIR]        run the launcher service",
            "  java -jar app-launcher.jar --install [--home DIR]    create the launcher-home layout",
            "  java -jar app-launcher.jar --add-app [--home DIR]    create an app configuration interactively",
            "  java -jar app-launcher.jar --validate [--home DIR]   check the configuration and exit",
            "  java -jar app-launcher.jar --ctl [--home DIR] status [id]",
            "  java -jar app-launcher.jar --ctl [--home DIR] start|stop|restart <id> [--cascade]",
            "  java -jar app-launcher.jar --ctl [--home DIR] start|stop --all",
            "  java -jar app-launcher.jar --ctl [--home DIR] update check|apply|cancel <id> [--version X] [--force]",
            "  java -jar app-launcher.jar --ctl [--home DIR] update status <id>",
            "  java -jar app-launcher.jar --ctl [--home DIR] logs <id> [--tail N]",
            "  java -jar app-launcher.jar --ctl [--home DIR] rotate-app-token <id>",
            "  java -jar app-launcher.jar --ctl [--home DIR] approve <id> [--yes]",
            "  java -jar app-launcher.jar --version | -v",
            "",
            "DIR defaults to the current directory. It holds launcher.properties, apps/*.properties and logs/.");

    private Main() {
    }

    public static String version() {
        String v = Main.class.getPackage() == null ? null : Main.class.getPackage().getImplementationVersion();
        return v == null || v.isBlank() ? "dev" : v;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out));
    }

    static int run(String[] args, PrintStream out) {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help")) {
            out.println(USAGE);
            return args.length == 0 ? 2 : 0;
        }
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        if (homeWithoutFolder(rest)) {
            // 값이 없는 --home 을 현재 폴더로 읽으면 엉뚱한 곳에 런처를 띄우거나 설정을 만든다 — 어떤 명령이든 먼저 거절한다
            out.println("--home needs a folder: --home DIR");
            return 2;
        }
        return switch (args[0]) {
            case "-v", "--version" -> {
                out.println("app-launcher " + version());
                yield 0;
            }
            case "--run", "run" -> runService(rest, out);
            case "--install" -> onlyHomeOption(rest) ? LauncherInstall.install(home(rest), out) : usageError(out, "--install [--home DIR]");
            case "--add-app", "add-app" -> onlyHomeOption(rest)
                    ? LauncherInstall.addApp(home(rest), new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), out)
                    : usageError(out, "--add-app [--home DIR]");
            case "--validate", "validate" -> validate(rest, out);
            case "--ctl", "ctl" -> Ctl.run(rest, out);
            default -> {
                out.println("unknown command: " + args[0]);
                out.println(USAGE);
                yield 2;
            }
        };
    }

    /** {@code --home DIR} 을 뽑는다. 없으면 현재 폴더. */
    public static Path home(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("--home")) return Path.of(args[i + 1]).toAbsolutePath().normalize();
        }
        return Path.of("").toAbsolutePath();
    }

    /** {@code --home} 뒤에 폴더가 없다 — 맨 끝이거나 바로 다음이 다른 옵션({@code --…}). */
    static boolean homeWithoutFolder(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--home") && (i + 1 >= args.length || args[i + 1].startsWith("--") || args[i + 1].isBlank())) return true;
        }
        return false;
    }

    private static boolean onlyHomeOption(String[] args) {
        boolean found = false;
        for (int i = 0; i < args.length; i++) {
            if (!args[i].equals("--home") || found || i + 1 >= args.length) return false;
            found = true;
            i++;
        }
        return true;
    }

    private static int usageError(PrintStream out, String usage) {
        out.println("usage: " + usage);
        return 2;
    }

    private static int runService(String[] args, PrintStream out) {
        LauncherService svc = new LauncherService(home(args), out);
        try {
            svc.start();
        } catch (ConfigException e) {
            out.println("[launcher] configuration error: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            out.println("[launcher] cannot start: " + e.getMessage());
            return 1;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(svc::stop, "launcher-shutdown"));
        try {
            svc.awaitStop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    private static int validate(String[] args, PrintStream out) {
        Path home = home(args);
        try {
            LauncherSettings s = LauncherSettings.load(home);
            AppSet set = AppSet.load(s.appsDir(), home, s.monitor());
            out.println("launcher.properties: ok (api " + s.apiBind() + ":" + s.apiPort() + ")");
            s.permissionWarnings().forEach(w -> out.println("  warning " + w));
            set.apps().keySet().forEach(id -> out.println("  ok      " + id));
            set.warnings().forEach((id, ws) -> ws.forEach(w -> out.println("  warning " + id + ": " + w)));
            set.errors().forEach((id, why) -> out.println("  ERROR   " + id + ": " + why));
            out.println("start order: " + String.join(" -> ", set.apps().keySet()));
            return set.errors().isEmpty() ? 0 : 1;
        } catch (ConfigException e) {
            out.println("launcher.properties: ERROR " + e.getMessage());
            return 1;
        } catch (Exception e) {
            out.println("ERROR " + e);
            return 1;
        }
    }
}
