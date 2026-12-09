package com.applauncher.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * hook 한 줄 — {@code http:<METHOD> <URL>} · {@code cmd:<명령>} · {@code builtin:<이름> <키=값>...}. DESIGN §8.1.
 * 값 안의 {@code ${version}} · {@code ${pre-update.<키>}} 는 실행 때 채운다({@link #resolve}).
 */
public record HookSpec(Kind kind, String method, String target, String builtin, Map<String, String> params, String raw) {

    public enum Kind { HTTP, CMD, BUILTIN }

    public static final Set<String> BUILTINS = Set.of("restore-sqlite");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT");

    /** 비어 있으면 null. 형식이 틀리면 {@link IllegalArgumentException}. */
    public static HookSpec parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        if (s.startsWith("http:")) {
            String rest = s.substring(5).strip();
            String[] parts = rest.split("\\s+", 2);
            if (parts.length != 2 || !METHODS.contains(parts[0].toUpperCase())) {
                throw new IllegalArgumentException("http hook must be 'http:<GET|POST|PUT> <url>': " + raw);
            }
            String url = parts[1].strip();
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                throw new IllegalArgumentException("http hook url must be http(s): " + raw);
            }
            return new HookSpec(Kind.HTTP, parts[0].toUpperCase(), url, null, Map.of(), s);
        }
        if (s.startsWith("cmd:")) {
            String cmd = s.substring(4).strip();
            if (cmd.isEmpty()) throw new IllegalArgumentException("cmd hook needs a command: " + raw);
            return new HookSpec(Kind.CMD, null, cmd, null, Map.of(), s);
        }
        if (s.startsWith("builtin:")) {
            List<String> tokens = AppConfigParser.split(s.substring(8));
            if (tokens.isEmpty() || !BUILTINS.contains(tokens.get(0))) {
                throw new IllegalArgumentException("unknown builtin hook (known: " + BUILTINS + "): " + raw);
            }
            Map<String, String> params = new LinkedHashMap<>();
            for (String t : tokens.subList(1, tokens.size())) {
                int eq = t.indexOf('=');
                if (eq <= 0) throw new IllegalArgumentException("builtin hook parameters are key=value: " + raw);
                params.put(t.substring(0, eq), t.substring(eq + 1));
            }
            return new HookSpec(Kind.BUILTIN, null, null, tokens.get(0), params, s);
        }
        throw new IllegalArgumentException("hook must start with http:, cmd: or builtin: — " + raw);
    }

    /** {@code ${name}} 를 값으로 바꾼다. 모르는 이름은 빈 문자열(값이 없는 출력 키를 참조한 경우). */
    public static String resolve(String text, Map<String, String> vars) {
        if (text == null || !text.contains("${")) return text;
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int start = text.indexOf("${", i);
            if (start < 0) {
                sb.append(text, i, text.length());
                break;
            }
            int end = text.indexOf('}', start);
            if (end < 0) {
                sb.append(text, i, text.length());
                break;
            }
            sb.append(text, i, start);
            sb.append(vars.getOrDefault(text.substring(start + 2, end), ""));
            i = end + 1;
        }
        return sb.toString();
    }
}
