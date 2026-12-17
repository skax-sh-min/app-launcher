package com.applauncher.supervisor;

import com.applauncher.config.AppConfigParser;
import com.applauncher.config.AppSet;
import com.applauncher.config.ConfigException;
import com.applauncher.config.ConfigKeys;
import com.applauncher.config.ConfigText;
import com.applauncher.config.LauncherSettings;
import com.applauncher.util.ConfFile;
import com.applauncher.util.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 설정 API — {@code GET}·{@code PUT /apps/{id}/config}(DESIGN §9.7 "런처 쪽"). 앱 설정 파일을 읽어 보이고, 키 단위로 고쳐 기동 때와 같은 규칙으로
 * 검증한 뒤 쓰고 바로 반영한다. 쓰기는 {@link AppManager} 가 자동 등록·승인과 같은 잠금 안에서 부른다.
 */
final class ConfigEditor {

    /** 앱마다 남기는 이전 설정 파일 수. */
    static final int HISTORY_KEEP = 20;
    /** 앱의 루프가 설정 변경을 받기를 기다리는 한도. */
    static final java.time.Duration LOOP_WAIT = java.time.Duration.ofSeconds(30);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final AppManager manager;
    private final LauncherSettings settings;
    /** 앱마다 런처가 지금 쓰고 있는 설정 파일 내용의 etag — 파일을 직접 고친 뒤 아직 반영하지 않았는지({@code applied}) 보인다. */
    private final Map<String, String> appliedEtag = new ConcurrentHashMap<>();

    ConfigEditor(AppManager manager, LauncherSettings settings) {
        this.manager = manager;
        this.settings = settings;
    }

    Path file(String id) {
        return settings.appsDir().resolve(id + ".properties");
    }

    /** 지금 파일 내용을 런처가 쓰고 있다고 적어 둔다 — 기동 때, 자동 등록·승인으로 파일을 쓴 뒤. */
    void remember(String id) {
        try {
            appliedEtag.put(id, etag(Files.readAllBytes(file(id))));
        } catch (IOException e) {
            appliedEtag.remove(id);
        }
    }

    // ═════════════════════════ GET ═════════════════════════

    OpResult view(String id) {
        AppSet set = manager.appSet();
        Supervisor s = manager.supervisor(id);
        String setError = set.errors().get(id);
        if (s == null && setError == null) return unknown(id);
        Path file = file(id);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return OpResult.error(404, "no-file", file + " does not exist");
        } catch (IOException e) {
            return OpResult.error(500, "io", "cannot read " + file + ": " + e.getMessage());
        }
        String text = decode(bytes);
        Map<String, String> raw = ConfFile.parseConfig(text);
        AppConfigParser.Checked c = AppConfigParser.check(raw, id, settings.home(), settings.monitor());
        List<Map<String, Object>> errors = new ArrayList<>();
        c.errors().forEach(e -> errors.add(problem(e, raw)));
        if (errors.isEmpty() && setError != null) errors.add(problem(setError, raw));   // 다른 앱과의 관계(선후 관계·home) 때문
        List<Map<String, Object>> keys = new ArrayList<>();
        c.effective().forEach((k, e) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("value", raw.get(k));
            m.put("effective", e.value());
            m.put("from", e.from());
            m.put("applies", ConfigKeys.READ_ONLY.contains(k) ? null : ConfigKeys.applies(k));
            m.put("readOnly", ConfigKeys.READ_ONLY.contains(k));
            keys.add(m);
        });
        raw.forEach((k, v) -> {
            if (ConfigKeys.KNOWN.contains(k) || k.startsWith("env.")) return;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("value", v);
            m.put("effective", null);
            m.put("from", "file");
            m.put("unknown", true);
            keys.add(m);
        });
        String etag = etag(bytes);
        return OpResult.ok("configuration of " + id)
                .with("appId", id)
                .with("file", file.toString())
                .with("etag", etag)
                .with("text", text)
                .with("state", s != null ? "loaded" : "config-error")
                // 파일을 직접 고친 뒤 런처를 재시작하지 않았으면 false — 저장하면 그 변경도 함께 반영된다
                .with("applied", s == null ? null : etag.equals(appliedEtag.get(id)))
                .with("errors", errors)
                .with("warnings", c.warnings())
                .with("keys", keys)
                .with("restartNeeded", s == null ? List.of() : s.restartNeeded());
    }

    // ═════════════════════════ PUT ═════════════════════════

    /**
     * @param ifMatch {@code If-Match} 헤더 — {@code GET} 의 {@code etag}. 없으면 428
     * @param body    {@code {"set": {키: 값}, "remove": [키]}} — 둘 다 비어도 된다(다시 검사만: 설정 오류 앱을 바뀐 것 없이 다시 등록)
     * @param actor   {@code X-Launcher-Actor} — 로그에 그대로 적는다(인증이 아니다)
     */
    OpResult update(String id, String ifMatch, Map<String, Object> body, boolean dryRun, String actor) {
        AppSet set = manager.appSet();
        Supervisor s = manager.supervisor(id);
        if (s == null && !set.errors().containsKey(id)) return unknown(id);
        if (s != null && s.locked()) return OpResult.error(409, "locked", id + " is managed by another launcher");
        if (s != null && s.busy()) return OpResult.error(409, "updating", id + " is being updated - change its settings after the update");

        // ── 요청 ──
        Map<String, String> put = new LinkedHashMap<>();
        Set<String> remove = new LinkedHashSet<>();
        Object setObj = body.get("set");
        Object removeObj = body.get("remove");
        if (setObj != null && !(setObj instanceof Map<?, ?>)) return badRequest("set must be an object of key: value");
        if (removeObj != null && !(removeObj instanceof List<?>)) return badRequest("remove must be a list of keys");
        if (setObj instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v == null) return badValue(k, "null is not a value - put the key in remove to go back to the default");
                if (!(v instanceof String || v instanceof Number || v instanceof Boolean)) return badValue(k, "the value must be text");
                put.put(k, String.valueOf(v).strip());
            }
        }
        if (removeObj instanceof List<?> l) {
            for (Object o : l) {
                if (!(o instanceof String k)) return badRequest("remove must be a list of keys");
                remove.add(k);
            }
        }
        for (String k : concat(put.keySet(), remove)) {
            if (ConfigKeys.READ_ONLY.contains(k)) {
                return OpResult.error(400, "read-only-key", k + " cannot be changed here"
                        + (k.equals("approved") ? " - approve the app instead" : " - edit the file and restart the launcher")).with("key", k);
            }
        }
        for (Map.Entry<String, String> e : put.entrySet()) {
            String k = e.getKey();
            if (!ConfigKeys.settable(k)) return OpResult.error(400, "unknown-key", "the launcher has no setting '" + k + "'").with("key", k);
            if (remove.contains(k)) return badRequest(k + " is both in set and remove");
            String why = ConfigText.valueProblem(e.getValue());
            if (why != null) return badValue(k, why);
        }
        if (ifMatch == null || ifMatch.isBlank()) {
            return OpResult.error(428, "etag-required", "send If-Match with the etag from GET /apps/" + id + "/config");
        }

        // ── 파일 ──
        Path file = file(id);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return OpResult.error(404, "no-file", file + " does not exist");
        } catch (IOException e) {
            return OpResult.error(500, "io", "cannot read " + file + ": " + e.getMessage());
        }
        String current = etag(bytes);
        if (!current.equals(ifMatch.strip())) {
            return OpResult.error(409, "config-changed", file + " changed since it was read - read it again").with("etag", current);
        }
        String text = decode(bytes);
        String edited = ConfigText.edit(text, put, remove);
        Map<String, String> before = ConfFile.parseConfig(text);
        Map<String, String> after = ConfFile.parseConfig(edited);
        List<Map<String, Object>> changed = new ArrayList<>();
        for (String k : concat(put.keySet(), remove)) {
            String from = before.get(k);
            String to = after.get(k);
            if (java.util.Objects.equals(from, to)) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("key", k);
            c.put("from", from);
            c.put("to", to);
            c.put("applies", ConfigKeys.applies(k));
            changed.add(c);
        }

        // ── 검증 — 기동 때와 같은 규칙 + 선후 관계 그래프 ──
        AppConfigParser.Checked checked = AppConfigParser.check(after, id, settings.home(), settings.monitor());
        List<Map<String, Object>> errors = new ArrayList<>();
        checked.errors().forEach(e -> errors.add(problem(e, after)));
        AppSet next = null;
        if (errors.isEmpty()) {
            try {
                next = set.replace(checked.config(), checked.warnings());
            } catch (ConfigException e) {
                e.problems().forEach(p -> errors.add(problem(p, after)));
            }
        }
        if (!errors.isEmpty()) {
            return OpResult.error(400, "invalid-config", "the change makes an invalid configuration - nothing was changed")
                    .with("errors", errors).with("changed", changed);
        }
        if (dryRun) {
            return OpResult.ok("valid - nothing was changed (dry run)")
                    .with("etag", current).with("changed", changed).with("warnings", checked.warnings())
                    .with("restartNeeded", s == null ? List.of() : s.restartNeededWith(checked.config()));
        }

        // ── 쓰고 반영 ──
        byte[] newBytes = edited.getBytes(StandardCharsets.UTF_8);
        AppSet nextSet = next;
        if (s != null) {
            String bad;
            // 루프가 다른 일(정상 종료 대기 등)로 오래 바쁘면 기다리다 그만둔다 — 그만둔 요청이 나중에 반영되지 않도록, 시작한 쪽만 쓴다
            java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                // 루프 안에서 — 업데이트는 루프에서 시작하므로 "업데이트 중이 아님 → 쓰기 → 바꿔 끼우기" 사이에 끼어들지 못한다
                java.util.concurrent.CompletableFuture<String> f = s.call(() -> {
                    if (!claimed.compareAndSet(false, true)) return "abandoned";
                    if (s.busy()) return "updating";
                    try {
                        write(id, file, bytes, newBytes);
                    } catch (IOException e) {
                        return "io: " + e.getMessage();
                    }
                    s.reconfigure(checked.config());
                    manager.swapSet(nextSet, null);
                    return null;
                });
                try {
                    bad = f.get(LOOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    if (claimed.compareAndSet(false, true)) {
                        return OpResult.error(503, "busy", id + " is busy (starting or stopping) - nothing was changed, try again");
                    }
                    bad = f.get(LOOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);   // 이미 시작했다 — 쓰고 바꿔 끼우는 것은 짧다
                }
            } catch (Exception e) {
                return OpResult.error(500, "internal", "the change may not have been applied: " + e);
            }
            if ("updating".equals(bad)) return OpResult.error(409, "updating", id + " is being updated - change its settings after the update");
            if (bad != null) return OpResult.error(500, "io", "cannot write " + file + ": " + bad.substring(4));
        } else {
            try {
                write(id, file, bytes, newBytes);
            } catch (IOException e) {
                return OpResult.error(500, "io", "cannot write " + file + ": " + e.getMessage());
            }
            manager.swapSet(nextSet, checked.config());
        }
        String newEtag = etag(newBytes);
        appliedEtag.put(id, newEtag);
        log(id, changed, actor, s == null);
        Supervisor now = manager.supervisor(id);
        return OpResult.ok(s == null ? "saved - " + id + " is registered now (stopped)" : "saved")
                .with("etag", newEtag)
                .with("changed", changed)
                .with("warnings", checked.warnings())
                .with("added", s == null)
                .with("restartNeeded", now == null ? List.of() : now.restartNeeded());
    }

    /** 고치기 전 파일을 이력으로 남기고, 임시 파일 → 원자적 이동. 이력은 {@code apps/} 밖에 둔다 — 기동 때 설정으로 읽히지 않게. */
    private void write(String id, Path file, byte[] old, byte[] next) throws IOException {
        Path dir = settings.home().resolve("history").resolve("apps").resolve(id);
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now(settings.timeZone()).format(STAMP);
        Path h = dir.resolve(stamp + ".properties");
        for (int n = 2; Files.exists(h); n++) h = dir.resolve(stamp + "-" + n + ".properties");
        Files.write(h, old, StandardOpenOption.CREATE_NEW);
        pruneHistory(dir);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, next);
        ConfFile.moveReplacing(tmp, file);
    }

    static void pruneHistory(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> all = files.filter(f -> f.getFileName().toString().endsWith(".properties"))
                    .sorted(Comparator.comparing((Path f) -> f.getFileName().toString()).reversed()).toList();
            for (Path old : all.subList(Math.min(HISTORY_KEEP, all.size()), all.size())) Files.deleteIfExists(old);
        } catch (IOException e) {
            Log.warn(null, "cannot prune the configuration history in " + dir + ": " + e.getMessage());
        }
    }

    /** {@code config changed via the admin API (127.0.0.1): health.interval -> 30s; java.opts -Xmx2g -> -Xmx3g; -restart.delay}. */
    private static void log(String id, List<Map<String, Object>> changed, String actor, boolean added) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> c : changed) {
            String k = (String) c.get("key");
            Object from = c.get("from");
            Object to = c.get("to");
            if (to == null) parts.add("-" + k);
            else if (k.startsWith("env.")) parts.add(k + " (" + (from == null ? "added" : "changed") + ")");   // 비밀일 수 있다
            else parts.add(k + (from == null ? "" : " " + from) + " -> " + to);
        }
        String who = actor == null ? "" : " (" + actor + ")";
        Log.info(id, "config " + (parts.isEmpty() ? "checked again" : "changed") + " via the admin API" + who
                + (parts.isEmpty() ? "" : ": " + String.join("; ", parts)));
        if (added) Log.info(id, "registered - its configuration is valid now (stopped until started)");
    }

    // ═════════════════════════ 도우미 ═════════════════════════

    /** 검증 오류 하나 — 어느 키의 것인지 알 수 있으면 {@code key} 를 채운다(설정 화면이 그 칸 밑에 보인다). */
    static Map<String, Object> problem(String message, Map<String, String> raw) {
        String key = null;
        Set<String> candidates = new LinkedHashSet<>(ConfigKeys.KNOWN);
        candidates.addAll(raw.keySet());
        for (String k : candidates) {
            if (message.startsWith(k) && (message.length() == k.length() || " :".indexOf(message.charAt(k.length())) >= 0)
                    && (key == null || k.length() > key.length())) {
                key = k;
            }
        }
        if (key == null && message.startsWith("depends on '")) key = "depends-on";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("message", message);
        return m;
    }

    static String etag(byte[] bytes) {
        try {
            return "\"sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String decode(byte[] bytes) {
        String t = new String(bytes, StandardCharsets.UTF_8);
        return t.startsWith("﻿") ? t.substring(1) : t;
    }

    private static List<String> concat(Set<String> a, Set<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private static OpResult unknown(String id) {
        return OpResult.error(404, "unknown-app", "no app named " + id);
    }

    private static OpResult badRequest(String message) {
        return OpResult.error(400, "bad-request", message);
    }

    private static OpResult badValue(String key, String message) {
        return OpResult.error(400, "bad-value", key + ": " + message).with("key", key);
    }
}
