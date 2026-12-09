package com.applauncher.config;

import java.util.Map;

/**
 * hook 한 줄 — {@code cmd:<명령>}. DESIGN §8.1. 셸로 실행하고(Windows {@code cmd.exe /c}, 그 밖 {@code /bin/sh -c}), 값 안의
 * {@code ${version}} · {@code ${from-version}} · {@code ${id}} · {@code ${home}} 은 실행 때 채운다({@link #resolve}).
 *
 * <p>예전의 {@code http:}(앱이 백업하고 경로를 돌려준다) · {@code builtin:restore-sqlite} 는 없앴다 — 데이터 백업·복원은 런처의 정해진
 * 단계다(DESIGN §7.4, §7.5).
 */
public record HookSpec(String command, String raw) {

    /** 비어 있으면 null. 형식이 틀리면 {@link IllegalArgumentException}. */
    public static HookSpec parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        if (s.startsWith("cmd:")) {
            String cmd = s.substring(4).strip();
            if (cmd.isEmpty()) throw new IllegalArgumentException("cmd hook needs a command: " + raw);
            return new HookSpec(cmd, s);
        }
        if (s.startsWith("http:") || s.startsWith("builtin:")) {
            throw new IllegalArgumentException("http: and builtin: hooks were removed — the launcher backs up and restores data itself "
                    + "(backup.paths) and asks the app before stopping (stop-check.url); hooks are cmd:<command> only: " + raw);
        }
        throw new IllegalArgumentException("hook must be cmd:<command> — " + raw);
    }

    /** {@code ${name}} 를 값으로 바꾼다. 모르는 이름은 빈 문자열. */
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
