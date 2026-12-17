package com.applauncher.console.web;

import com.applauncher.console.launcher.Models.ConfigView;
import com.applauncher.console.launcher.Models.KeyView;
import com.applauncher.console.launcher.Models.Problem;
import com.applauncher.console.web.KeyCatalog.Def;
import com.applauncher.console.web.KeyCatalog.Group;
import com.applauncher.console.web.KeyCatalog.Kind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 설정 화면의 모델과 폼 → 변경 — DESIGN §9.7 "설정 화면".
 *
 * <p>폼의 칸 이름은 {@code v.<키>}. 규칙:
 * <ul>
 *   <li>칸이 <b>없으면</b>(막힌 칸은 브라우저가 보내지 않는다) 그대로.</li>
 *   <li>칸이 비었으면 기본값으로 — 파일에 있으면 그 줄을 지운다.</li>
 *   <li>파일의 값과 다르면 그 값으로.</li>
 * </ul>
 * 🔒 키(실행·환경변수·업데이트 소스·백업·hook)는 LAN 에서 막힌 칸으로 보이고, 보내 와도 컨트롤러가 403 으로 거절한다(③). LAN 에는 {@code env.*}
 * 값을 싣지 않는다 — 가린 값만 보인다.
 */
public final class ConfigForms {

    private ConfigForms() {
    }

    public static final String MASK = "●●●●";
    static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** 칸 하나. {@code value} 는 입력에 넣을 값(파일의 값, 없으면 빈 값), {@code effective} 는 런처가 쓰는 값. */
    public record Field(String key, String id, String label, String help, Kind kind, List<String> choices, String value,
                        boolean inFile, boolean masked, boolean disabled, String effective, String from, String applies, String error) {
        /** 비었을 때 보이는 안내 — 기본값. 파일에 있는 키면 {@code effective} 는 파일의 값이라 기본값을 모른다. */
        public String placeholder() {
            if (inFile) return "비우면 기본값";
            if (effective == null || effective.isEmpty()) return "기본값 없음";
            return ("monitor".equals(from) ? "런처 기본(monitor.*) " : "기본값 ") + effective;
        }

        public String appliesLabel() {
            if (applies == null) return "";
            return switch (applies) {
                case "now" -> "즉시";
                case "next-start" -> "다음 시작부터";
                case "next-update" -> "다음 업데이트부터";
                default -> applies;
            };
        }

        public String fromLabel() {
            if (from == null) return "";
            return switch (from) {
                case "file" -> "파일";
                case "monitor" -> "런처 기본(monitor.*)";
                default -> "기본값";
            };
        }
    }

    public record GroupView(Group group, List<Field> fields, boolean lockedHere) {
    }

    /**
     * @param launcherPc 🔒 키를 고칠 수 있는가(③)
     * @param remote     원격 앱 — 원격 앱에 쓸 수 있는 키만 보인다
     */
    public record Page(ConfigView view, List<GroupView> groups, List<String> generalErrors, String rawText, boolean launcherPc,
                       boolean remote) {
        public boolean configError() {
            return "config-error".equals(view.state());
        }
    }

    /** 변경 — 런처의 {@code PUT} 본문. {@code locked} 는 그중 🔒 키. */
    public record Change(Map<String, String> set, List<String> remove, List<String> locked, List<String> problems) {
        public int size() {
            return set.size() + remove.size();
        }
    }

    // ═════════════════════════ 화면 ═════════════════════════

    public static Page page(ConfigView v, boolean launcherPc, boolean remote, List<Problem> errors) {
        Map<String, String> byKey = new LinkedHashMap<>();
        List<String> general = new ArrayList<>();
        for (Problem p : errors == null ? List.<Problem>of() : errors) {
            if (p.key() != null && v.key(p.key()) != null) byKey.merge(p.key(), p.message(), (a, b) -> a + "; " + b);
            else general.add(p.message());
        }
        Map<Group, List<Field>> groups = new LinkedHashMap<>();
        for (Group g : Group.values()) groups.put(g, new ArrayList<>());
        for (KeyView k : v.keys() == null ? List.<KeyView>of() : v.keys()) {
            if (remote && !KeyCatalog.forRemote(k.key())) continue;
            Def d = KeyCatalog.def(k.key());
            Group g = Boolean.TRUE.equals(k.unknown()) ? Group.OTHER : d.group();
            boolean env = k.key().startsWith("env.");
            boolean masked = env && !launcherPc;
            boolean disabled = Boolean.TRUE.equals(k.readOnly()) || g == Group.OTHER || g == Group.FIXED || (g.locked() && !launcherPc);
            String value = masked ? MASK : k.value() == null ? "" : k.value();
            groups.get(g).add(new Field(k.key(), id(k.key()), d.label(), d.help(), d.kind(), choices(d), value, k.value() != null, masked,
                    disabled, masked ? null : k.effective(), k.from(), k.applies(), byKey.get(k.key())));
        }
        List<GroupView> out = new ArrayList<>();
        groups.forEach((g, fields) -> {
            if (!fields.isEmpty() || (g == Group.ENV && !remote)) out.add(new GroupView(g, fields, g.locked() && !launcherPc));
        });
        return new Page(v, out, general, launcherPc ? v.text() : maskEnv(v.text()), launcherPc, remote);
    }

    private static List<String> choices(Def d) {
        if (d.kind() == Kind.BOOL) return List.of("true", "false");
        return d.choices();
    }

    /** 칸의 HTML id — 키의 점·줄표를 밑줄로({@code hx-swap-oob} 가 id 로 찾는다). */
    public static String id(String key) {
        return "f-" + key.replaceAll("[^A-Za-z0-9]", "_");
    }

    /** LAN 에 보이는 원문 — {@code env.*} 값을 가린다(CSS 로 가리는 것이 아니라 싣지 않는다). */
    static String maskEnv(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            String t = line.stripLeading();
            int eq = t.indexOf('=');
            if (!t.startsWith("#") && t.startsWith("env.") && eq > 0) {
                sb.append(line, 0, line.length() - t.length()).append(t, 0, eq + 1).append(MASK);
                if (line.endsWith("\r")) sb.append('\r');
            } else {
                sb.append(line);
            }
            sb.append('\n');
        }
        return sb.substring(0, sb.length() - 1);
    }

    // ═════════════════════════ 폼 → 변경 ═════════════════════════

    /**
     * 폼을 지금 파일과 견줘 변경을 만든다.
     *
     * @param params 요청 매개변수 — {@code v.<키>}, 새 환경변수 {@code newEnvName}·{@code newEnvValue}, 지울 모르는 키 {@code rm}
     */
    public static Change diff(ConfigView v, Map<String, String[]> params) {
        Map<String, String> set = new LinkedHashMap<>();
        Set<String> remove = new LinkedHashSet<>();
        List<String> problems = new ArrayList<>();
        params.forEach((name, values) -> {
            if (!name.startsWith("v.") || values.length == 0) return;
            String key = name.substring(2);
            KeyView k = v.key(key);
            if (k == null || Boolean.TRUE.equals(k.readOnly()) || Boolean.TRUE.equals(k.unknown())) {
                problems.add(key + ": 바꿀 수 없는 칸입니다");
                return;
            }
            String value = values[0].strip();
            if (MASK.equals(value)) return;                              // 가린 값을 되돌려 보냈다 — 그대로
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                problems.add(key + ": 줄바꿈은 넣을 수 없습니다");
                return;
            }
            String file = k.value();
            if (value.isEmpty()) {
                if (file != null) remove.add(key);
            } else if (!value.equals(file)) {
                set.put(key, value);
            }
        });
        String envName = first(params, "newEnvName").strip();
        if (!envName.isEmpty()) {
            if (!ENV_NAME.matcher(envName).matches()) problems.add("환경변수 이름은 영문자·숫자·밑줄만 됩니다: '" + envName + "'");
            else set.put("env." + envName, first(params, "newEnvValue").strip());
        }
        for (String key : params.getOrDefault("rm", new String[0])) {
            KeyView k = v.key(key);
            if (k != null && Boolean.TRUE.equals(k.unknown())) remove.add(key);
        }
        return withLocked(set, remove, problems);
    }

    /** 확인 모달이 실어 보낸 변경 — {@code set.<키>} 와 {@code remove}. */
    public static Change fromReview(Map<String, String[]> params) {
        Map<String, String> set = new LinkedHashMap<>();
        Set<String> remove = new LinkedHashSet<>();
        params.forEach((name, values) -> {
            if (name.startsWith("set.") && values.length > 0) set.put(name.substring(4), values[0]);
        });
        for (String key : params.getOrDefault("remove", new String[0])) remove.add(key);
        return withLocked(set, remove, new ArrayList<>());
    }

    private static Change withLocked(Map<String, String> set, Set<String> remove, List<String> problems) {
        List<String> locked = new ArrayList<>();
        for (String k : set.keySet()) {
            if (KeyCatalog.locked(k)) locked.add(k);
        }
        for (String k : remove) {
            if (KeyCatalog.locked(k)) locked.add(k);
        }
        return new Change(set, List.copyOf(remove), locked, problems);
    }

    private static String first(Map<String, String[]> params, String name) {
        String[] v = params.get(name);
        return v == null || v.length == 0 ? "" : v[0];
    }
}
