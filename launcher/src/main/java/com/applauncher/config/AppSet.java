package com.applauncher.config;

import com.applauncher.util.ConfFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 등록된 앱 전체 — 정상 설정, 설정 오류, 선후 관계 그래프. DESIGN §4.3 · §5.6.
 *
 * <p>규칙: 설정 오류는 <b>그 앱과 그 앱에 (직간접으로) 기대는 앱</b>만 등록하지 않는다. 관계없는 앱은 정상으로 남는다.
 */
public final class AppSet {

    private final Map<String, AppConfig> apps;          // 시작 순서(위상 정렬)
    private final Map<String, String> errors;           // id → 사유 (파일 이름 기준)
    private final Map<String, List<String>> warnings;
    private final Map<String, Set<String>> requiredBy;

    private AppSet(Map<String, AppConfig> apps, Map<String, String> errors, Map<String, List<String>> warnings) {
        this.apps = apps;
        this.errors = errors;
        this.warnings = warnings;
        Map<String, Set<String>> rb = new HashMap<>();
        for (AppConfig a : apps.values()) {
            rb.computeIfAbsent(a.id(), k -> new LinkedHashSet<>());
            for (String d : a.deps().dependsOn()) rb.computeIfAbsent(d, k -> new LinkedHashSet<>()).add(a.id());
        }
        this.requiredBy = rb;
    }

    /** {@code dir} 의 {@code *.properties} 를 모두 읽는다. 폴더가 없으면 빈 묶음. */
    public static AppSet load(Path dir, Path launcherHome) throws IOException {
        return load(dir, launcherHome, MonitorDefaults.DEFAULT);
    }

    /** @param monitor 자동 등록 앱의 감시 주기 기본값({@code monitor.*}) */
    public static AppSet load(Path dir, Path launcherHome, MonitorDefaults monitor) throws IOException {
        Map<String, Map<String, String>> raw = new TreeMap<>();
        Map<String, String> readErrors = new LinkedHashMap<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".properties")).sorted().toList()) {
                    String name = f.getFileName().toString();
                    String id = name.substring(0, name.length() - ".properties".length());
                    try {
                        raw.put(id, ConfFile.readConfig(f));
                    } catch (IOException e) {
                        readErrors.put(id, "cannot read " + name + ": " + e.getMessage());
                    }
                }
            }
        }
        AppSet set = of(raw, launcherHome, monitor);
        set.errors.putAll(readErrors);
        return set;
    }

    /** 이미 읽은 키-값들로 — 테스트와 {@link #load} 가 쓴다. */
    public static AppSet of(Map<String, Map<String, String>> rawById, Path launcherHome) {
        return of(rawById, launcherHome, MonitorDefaults.DEFAULT);
    }

    public static AppSet of(Map<String, Map<String, String>> rawById, Path launcherHome, MonitorDefaults monitor) {
        Map<String, AppConfig> ok = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Map<String, List<String>> warnings = new LinkedHashMap<>();
        rawById.forEach((fileId, raw) -> {
            try {
                AppConfigParser.Parsed p = AppConfigParser.parse(raw, fileId, launcherHome, monitor);
                ok.put(fileId, p.config());
                if (!p.warnings().isEmpty()) warnings.put(fileId, p.warnings());
            } catch (ConfigException e) {
                errors.put(fileId, String.join("; ", e.problems()));
            }
        });

        // 같은 home 을 두 앱이 쓰면 둘 다 거절
        Map<Path, List<String>> byHome = new HashMap<>();
        ok.values().forEach(a -> byHome.computeIfAbsent(a.home(), k -> new ArrayList<>()).add(a.id()));
        byHome.forEach((home, ids) -> {
            if (ids.size() > 1) ids.forEach(id -> errors.put(id, "home " + home + " is shared with " + ids));
        });
        ids(errors).forEach(ok::remove);

        // 없는 선행 앱
        for (AppConfig a : List.copyOf(ok.values())) {
            for (String d : a.deps().dependsOn()) {
                if (!ok.containsKey(d) && !errors.containsKey(d)) errors.put(a.id(), "depends-on: no app named '" + d + "'");
            }
        }
        ids(errors).forEach(ok::remove);

        // 순환
        for (List<String> cycle : cycles(ok)) {
            for (String id : cycle) errors.put(id, "depends-on cycle: " + String.join(" -> ", cycle) + " -> " + cycle.get(0));
        }
        ids(errors).forEach(ok::remove);

        // 오류 난 앱에 기대는 앱 (반복해서 전파)
        boolean changed = true;
        while (changed) {
            changed = false;
            for (AppConfig a : List.copyOf(ok.values())) {
                for (String d : a.deps().dependsOn()) {
                    if (errors.containsKey(d)) {
                        errors.put(a.id(), "depends on '" + d + "' which has a configuration error");
                        ok.remove(a.id());
                        changed = true;
                        break;
                    }
                }
            }
        }
        return new AppSet(topoSort(ok), errors, warnings);
    }

    private static Set<String> ids(Map<String, String> errors) {
        return new HashSet<>(errors.keySet());
    }

    /** 순환마다 그 경로. 같은 순환은 한 번만. */
    static List<List<String>> cycles(Map<String, AppConfig> apps) {
        List<List<String>> found = new ArrayList<>();
        Set<String> done = new HashSet<>();
        Set<Set<String>> seen = new HashSet<>();
        for (String start : apps.keySet()) {
            Deque<String> path = new ArrayDeque<>();
            dfs(start, apps, path, new HashSet<>(), done, found, seen);
        }
        return found;
    }

    private static void dfs(String id, Map<String, AppConfig> apps, Deque<String> path, Set<String> onPath, Set<String> done,
                            List<List<String>> found, Set<Set<String>> seen) {
        if (done.contains(id)) return;
        if (onPath.contains(id)) {
            List<String> p = new ArrayList<>(path);
            List<String> cycle = new ArrayList<>(p.subList(p.indexOf(id), p.size()));
            if (seen.add(new HashSet<>(cycle))) found.add(cycle);
            return;
        }
        AppConfig a = apps.get(id);
        if (a == null) return;
        onPath.add(id);
        path.addLast(id);
        for (String d : a.deps().dependsOn()) dfs(d, apps, path, onPath, done, found, seen);
        path.removeLast();
        onPath.remove(id);
        done.add(id);
    }

    /** 선행 앱이 먼저 오도록 — 같은 단계에서는 id 순(결과가 늘 같게). */
    private static Map<String, AppConfig> topoSort(Map<String, AppConfig> apps) {
        Map<String, Integer> indegree = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        apps.keySet().forEach(id -> indegree.put(id, 0));
        for (AppConfig a : apps.values()) {
            for (String d : a.deps().dependsOn()) {
                indegree.merge(a.id(), 1, Integer::sum);
                dependents.computeIfAbsent(d, k -> new ArrayList<>()).add(a.id());
            }
        }
        Map<String, AppConfig> out = new LinkedHashMap<>();
        List<String> ready = new ArrayList<>(indegree.entrySet().stream().filter(e -> e.getValue() == 0).map(Map.Entry::getKey).toList());
        while (!ready.isEmpty()) {
            ready.sort(Comparator.naturalOrder());
            String id = ready.remove(0);
            out.put(id, apps.get(id));
            for (String dep : dependents.getOrDefault(id, List.of())) {
                if (indegree.merge(dep, -1, Integer::sum) == 0) ready.add(dep);
            }
        }
        return out;
    }

    /**
     * 앱 하나를 더한 새 묶음 — 자동 등록(DESIGN §9.6)이 실행 중에 앱을 더할 때. 선후 관계가 없는 앱만 받으므로 그래프 검증은 필요 없다. 원래 묶음은
     * 그대로다(읽는 쪽이 옛 묶음을 들고 있어도 안전하게).
     */
    public AppSet plus(AppConfig c, List<String> appWarnings) {
        if (!c.deps().dependsOn().isEmpty()) throw new IllegalArgumentException("an app added at runtime cannot have depends-on");
        if (apps.containsKey(c.id()) || errors.containsKey(c.id())) throw new IllegalArgumentException("app " + c.id() + " already exists");
        Map<String, AppConfig> a = new LinkedHashMap<>(apps);
        a.put(c.id(), c);
        Map<String, List<String>> w = new LinkedHashMap<>(warnings);
        if (!appWarnings.isEmpty()) w.put(c.id(), List.copyOf(appWarnings));
        return new AppSet(a, new LinkedHashMap<>(errors), w);
    }

    /**
     * 앱 하나의 설정을 바꾼(설정 오류였던 앱이면 더한) 새 묶음 — 설정 API(DESIGN §9.7). 기동 때와 같은 그래프 규칙: 같은 home, 없는 선행 앱,
     * 설정 오류인 선행 앱, 순환이면 {@link ConfigException}. 다른 앱은 그대로다 — 이 앱 탓에 설정 오류였던 앱은 각자 다시 검사해야 등록된다.
     * 원래 묶음은 그대로다.
     */
    public AppSet replace(AppConfig c, List<String> appWarnings) {
        List<String> problems = new ArrayList<>();
        for (AppConfig o : apps.values()) {
            if (!o.id().equals(c.id()) && o.home().equals(c.home())) problems.add("home " + c.home() + " is shared with " + o.id());
        }
        for (String d : c.deps().dependsOn()) {
            if (errors.containsKey(d) && !d.equals(c.id())) problems.add("depends on '" + d + "' which has a configuration error");
            else if (!apps.containsKey(d)) problems.add("depends-on: no app named '" + d + "'");
        }
        Map<String, AppConfig> a = new LinkedHashMap<>(apps);
        a.put(c.id(), c);
        for (List<String> cycle : cycles(a)) {
            if (cycle.contains(c.id())) problems.add("depends-on cycle: " + String.join(" -> ", cycle) + " -> " + cycle.get(0));
        }
        if (!problems.isEmpty()) throw new ConfigException(problems);
        Map<String, String> e = new LinkedHashMap<>(errors);
        e.remove(c.id());
        Map<String, List<String>> w = new LinkedHashMap<>(warnings);
        w.remove(c.id());
        if (!appWarnings.isEmpty()) w.put(c.id(), List.copyOf(appWarnings));
        return new AppSet(topoSort(a), e, w);
    }

    // ── 조회 ──

    /** 정상 등록된 앱 — 시작 순서. */
    public Map<String, AppConfig> apps() {
        return apps;
    }

    public Map<String, String> errors() {
        return errors;
    }

    public Map<String, List<String>> warnings() {
        return warnings;
    }

    /** 이 앱에 직접 기대는 앱들. */
    public Set<String> requiredBy(String id) {
        return requiredBy.getOrDefault(id, Set.of());
    }

    /** 이 앱의 선행 앱 전부(직간접) — 시작 순서. */
    public List<String> allDependencies(String id) {
        Set<String> acc = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>(apps.containsKey(id) ? apps.get(id).deps().dependsOn() : List.of());
        while (!todo.isEmpty()) {
            String d = todo.pop();
            if (acc.add(d) && apps.containsKey(d)) todo.addAll(apps.get(d).deps().dependsOn());
        }
        return apps.keySet().stream().filter(acc::contains).toList();
    }

    /** 이 앱에 기대는 앱 전부(직간접) — 시작 순서. */
    public List<String> allDependents(String id) {
        Set<String> acc = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>(requiredBy(id));
        while (!todo.isEmpty()) {
            String d = todo.pop();
            if (acc.add(d)) todo.addAll(requiredBy(d));
        }
        return apps.keySet().stream().filter(acc::contains).toList();
    }
}
