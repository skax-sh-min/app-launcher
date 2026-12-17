package com.applauncher.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 사람이 쓴 앱 설정 파일을 <b>줄 단위로</b> 고친다 — 순서·주석·빈 줄·모르는 키를 그대로 둔다(DESIGN §9.7 "PUT 의 처리" 4).
 *
 * <ul>
 *   <li>있는 키는 그 줄의 값만 바꾸고 값 뒤 주석(공백 + {@code #})과 들여쓰기·{@code =} 둘레의 공백은 남긴다.</li>
 *   <li>같은 키가 여러 줄이면 — 읽을 때 뒤의 것이 이기므로({@link com.applauncher.util.ConfFile}) — 마지막 줄을 바꾸고 앞의 줄들은 지운다.</li>
 *   <li>없는 키는 파일 끝에 붙인다. 지우는 키는 그 줄(들)을 지운다.</li>
 *   <li>줄바꿈은 원래 파일의 것({@code \r\n} 이면 그대로), 끝은 줄바꿈 하나. 첫 줄의 BOM 은 버린다.</li>
 * </ul>
 */
public final class ConfigText {

    private ConfigText() {
    }

    /** 값으로 넣을 수 없으면 그 사유, 넣을 수 있으면 null — 줄바꿈과, 읽을 때 주석으로 잘릴 {@code " #"}·맨 앞의 {@code #}. */
    public static String valueProblem(String value) {
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) return "the value cannot contain a line break";
        if (commentStart(value) >= 0) return "the value cannot contain ' #' or start with '#' - it would be read as a comment";
        return null;
    }

    /**
     * @param set    넣을 값(앞뒤 공백은 지운 것) — 키 순서대로 붙인다
     * @param remove 지울 키
     */
    public static String edit(String text, Map<String, String> set, Collection<String> remove) {
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(text.lines().toList());
        if (!lines.isEmpty() && lines.get(0).startsWith("﻿")) lines.set(0, lines.get(0).substring(1));

        // 키마다 마지막 줄
        Map<String, Integer> last = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String k = keyOf(lines.get(i));
            if (k != null) last.put(k, i);
        }
        Set<String> drop = new LinkedHashSet<>(remove);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String k = keyOf(line);
            if (k == null) {
                out.add(line);
            } else if (drop.contains(k)) {
                // 지운다
            } else if (set.containsKey(k)) {
                if (last.get(k) == i) out.add(replaceValue(line, set.get(k)));   // 앞의 같은 키 줄은 지운다
            } else {
                out.add(line);
            }
        }
        // 파일 끝의 빈 줄 뒤가 아니라 마지막 내용 줄 뒤에 붙인다
        int end = out.size();
        while (end > 0 && out.get(end - 1).isBlank()) end--;
        List<String> added = new ArrayList<>();
        set.forEach((k, v) -> {
            if (!last.containsKey(k)) added.add(k + "=" + v);
        });
        out.addAll(end, added);
        return String.join(nl, out) + nl;
    }

    /** 키 줄이면 키, 아니면(빈 줄·주석·{@code =} 없음) null — {@link com.applauncher.util.ConfFile} 이 읽는 규칙과 같다. */
    static String keyOf(String line) {
        String t = line.strip();
        if (t.startsWith("﻿")) t = t.substring(1).strip();
        if (t.isEmpty() || t.startsWith("#")) return null;
        int eq = t.indexOf('=');
        if (eq <= 0) return null;
        return t.substring(0, eq).strip();
    }

    /** 줄의 값만 바꾼다 — {@code =} 까지와 값 앞의 공백, 값 뒤 주석(과 그 앞의 공백)은 그대로. */
    static String replaceValue(String line, String value) {
        int eq = line.indexOf('=');
        String head = line.substring(0, eq + 1);
        String rest = line.substring(eq + 1);
        String lead = rest.substring(0, rest.length() - rest.stripLeading().length());
        String body = rest.substring(lead.length());
        int c = commentStart(body);
        if (c < 0) return head + lead + value;
        String before = body.substring(0, c);
        String gap = before.substring(before.stripTrailing().length());
        if (gap.isEmpty()) gap = " ";
        return head + lead + value + gap + body.substring(c);
    }

    /** 값 안의 주석 시작 — 맨 앞의 {@code #} 이거나 공백 바로 뒤의 {@code #}. 없으면 -1. */
    static int commentStart(String value) {
        if (value.startsWith("#")) return 0;
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && Character.isWhitespace(value.charAt(i - 1))) return i;
        }
        return -1;
    }
}
