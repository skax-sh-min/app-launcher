package com.applauncher.cli;

import com.applauncher.Main;
import com.applauncher.config.LauncherSettings;
import com.applauncher.util.Json;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@code --ctl ...} — 같은 home 의 {@code launcher.properties} · {@code launcher.token} 으로 관리 API 를 부른다. DESIGN §9.2. */
public final class Ctl {

    private Ctl() {
    }

    public static int run(String[] args, PrintStream out) {
        return run(args, out, new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    /** @param in 승인 확인 답을 읽는 곳 — 시험이 바꾼다 */
    public static int run(String[] args, PrintStream out, java.io.BufferedReader in) {
        Path home = Main.home(args);
        List<String> a = new ArrayList<>();
        boolean cascade = false;
        boolean all = false;
        boolean force = false;
        boolean yes = false;
        String version = null;
        String tail = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--home" -> i++;
                case "--cascade" -> cascade = true;
                case "--all" -> all = true;
                case "--force" -> force = true;
                case "--yes" -> yes = true;
                case "--version" -> version = i + 1 < args.length ? args[++i] : null;
                case "--tail" -> tail = i + 1 < args.length ? args[++i] : null;
                default -> a.add(args[i]);
            }
        }
        if (a.isEmpty()) {
            out.println("--ctl needs a command (status, start, stop, restart, update, logs, rotate-app-token, approve)");
            return 2;
        }
        String method;
        String path;
        String cmd = a.get(0);
        String id = a.size() > 1 ? a.get(1) : null;
        switch (cmd) {
            case "status" -> {
                method = "GET";
                path = id == null ? "/apps" : "/apps/" + id;
            }
            case "start", "stop" -> {
                method = "POST";
                if (all) path = "/apps/" + cmd + "-all";
                else if (id == null) return need(out, cmd + " <id> | --all");
                else path = "/apps/" + id + "/" + cmd + (cascade && cmd.equals("stop") ? "?cascade=true" : "");
            }
            case "restart" -> {
                if (id == null) return need(out, "restart <id>");
                method = "POST";
                path = "/apps/" + id + "/restart";
            }
            case "approve" -> {
                if (id == null) return need(out, "approve <id> [--yes]");
                return approve(home, id, yes, out, in);
            }
            case "rotate-app-token" -> {
                if (id == null) return need(out, "rotate-app-token <id>");
                method = "POST";
                path = "/apps/" + id + "/rotate-app-token";
            }
            case "logs" -> {
                if (id == null) return need(out, "logs <id>");
                method = "GET";
                path = "/apps/" + id + "/logs" + (tail == null ? "" : "?tail=" + URLEncoder.encode(tail, StandardCharsets.UTF_8));
            }
            case "update" -> {
                String sub = id;
                String app = a.size() > 2 ? a.get(2) : null;
                if (sub == null || app == null) return need(out, "update check|apply|cancel|status <id>");
                switch (sub) {
                    case "check" -> {
                        method = "POST";
                        path = "/apps/" + app + "/update/check";
                    }
                    case "apply" -> {
                        if (version == null) return need(out, "update apply <id> --version X [--force]");
                        method = "POST";
                        path = "/apps/" + app + "/update/apply?version=" + URLEncoder.encode(version, StandardCharsets.UTF_8)
                                + (force ? "&force=true" : "");
                    }
                    case "cancel" -> {
                        method = "POST";
                        path = "/apps/" + app + "/update/cancel";
                    }
                    case "status" -> {
                        method = "GET";
                        path = "/apps/" + app + "/update";
                    }
                    default -> {
                        return need(out, "update check|apply|cancel|status <id>");
                    }
                }
            }
            default -> {
                out.println("unknown ctl command: " + cmd);
                return 2;
            }
        }
        try {
            HttpResponse<String> res = call(home, method, path, out);
            if (res == null) return 1;
            print(out, cmd, res.body());
            return res.statusCode() / 100 == 2 ? 0 : 1;
        } catch (IOException e) {
            out.println("cannot reach the launcher API: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } catch (RuntimeException e) {
            out.println("error: " + e.getMessage());
            return 1;
        }
    }

    /** 관리 API 를 부른다. 토큰 파일이 없으면 알리고 null. */
    private static HttpResponse<String> call(Path home, String method, String path, PrintStream out) throws IOException, InterruptedException {
        LauncherSettings s = LauncherSettings.load(home);
        if (!Files.isRegularFile(s.tokenFile())) {
            out.println("no " + s.tokenFile() + " - is the launcher running in " + home + "?");
            return null;
        }
        String token = Files.readString(s.tokenFile(), StandardCharsets.UTF_8).strip();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(s.localApiUrl(s.apiPort()) + path))
                .timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * 자동 등록 앱의 승인 — 무엇을 승인하는지(jar · 명령 · 경고) 먼저 보이고 확인을 받는다. 승인하면 런처가 그 jar 를 자기 서비스 계정으로 띄울 수
     * 있게 된다(DESIGN §9.6).
     */
    @SuppressWarnings("unchecked")
    private static int approve(Path home, String id, boolean yes, PrintStream out, java.io.BufferedReader in) {
        try {
            HttpResponse<String> info = call(home, "GET", "/apps/" + id + "/approve", out);
            if (info == null) return 1;
            if (info.statusCode() != 200) {
                out.println(info.body());
                return 1;
            }
            Map<String, Object> app = (Map<String, Object>) Json.parseObject(info.body()).get("app");
            if (Boolean.TRUE.equals(app.get("approved"))) {
                out.println(id + " is already approved");
                return 0;
            }
            out.println("approving " + id + " lets the launcher start this as its own service account:");
            out.println("  home      " + nz(app.get("home")));
            out.println("  jar       " + nz(app.get("jar")));
            out.println("  size      " + nz(app.get("jarBytes")) + " bytes, owner " + nz(app.get("jarOwner")));
            out.println("  sha-256   " + nz(app.get("jarSha256")));
            out.println("  java      " + nz(app.get("javaBin")));
            out.println("  java.opts " + nz(app.get("javaOpts")));
            out.println("  args      " + nz(app.get("args")));
            if (app.get("warnings") instanceof List<?> ws) ws.forEach(w -> out.println("  WARNING   " + w));
            if (!yes) {
                out.print("approve " + id + "? [y/N] ");
                out.flush();
                String answer = in.readLine();
                if (answer == null || !answer.strip().equalsIgnoreCase("y") && !answer.strip().equalsIgnoreCase("yes")) {
                    out.println("not approved");
                    return 1;
                }
            }
            HttpResponse<String> res = call(home, "POST", "/apps/" + id + "/approve", out);
            if (res == null) return 1;
            out.println(res.body());
            return res.statusCode() / 100 == 2 ? 0 : 1;
        } catch (IOException e) {
            out.println("cannot reach the launcher API: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } catch (RuntimeException e) {
            out.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static int need(PrintStream out, String usage) {
        out.println("usage: --ctl " + usage);
        return 2;
    }

    /** 목록은 표로, 로그는 줄로, 나머지는 JSON 그대로. */
    @SuppressWarnings("unchecked")
    private static void print(PrintStream out, String cmd, String body) {
        Object v;
        try {
            v = Json.parse(body);
        } catch (Json.JsonException e) {
            out.println(body);
            return;
        }
        if (cmd.equals("status") && v instanceof Map<?, ?> m && m.get("apps") instanceof List<?> apps) {
            out.printf("%-20s %-12s %-16s %-8s %s%n", "APP", "STATE", "VERSION", "PID", "REASON");
            boolean pending = false;
            for (Object o : apps) {
                Map<String, Object> app = (Map<String, Object>) o;
                boolean unapproved = Boolean.FALSE.equals(app.get("approved"));
                pending |= unapproved;
                String where = app.get("remoteHost") == null ? "" : "[remote " + app.get("remoteHost") + "] ";
                out.printf("%-20s %-12s %-16s %-8s %s%n", app.get("id"), app.get("state") + (unapproved ? "*" : ""),
                        nz(app.get("version")), nz(app.get("pid")), where + nz(app.get("reason")));
            }
            if (pending) out.println("* registered itself, not approved yet - the launcher does not start it: --ctl approve <id>");
            return;
        }
        if (cmd.equals("logs") && v instanceof Map<?, ?> m && m.get("lines") instanceof List<?> lines) {
            lines.forEach(out::println);
            return;
        }
        out.println(body);
    }

    private static String nz(Object o) {
        return o == null ? "-" : o.toString();
    }
}
