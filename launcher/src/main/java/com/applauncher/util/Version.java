package com.applauncher.util;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 버전 — 숫자 2~4개 + 선택 한정자({@code 0.5.7}, {@code 1.2.3.4}, {@code 0.6.0-SNAPSHOT}). 앞의 {@code v} 는 떼고 읽는다.
 *
 * <p>규칙은 RAG-Agent {@code AppVersion} 과 같다: 숫자 하나뿐인 것({@code 2026-11-16}, {@code v7})은 버전이 아니다 — 날짜 태그를 "버전 2026"
 * 으로 읽어 모든 릴리즈보다 새것으로 보는 일을 막는다. 같은 번호에서는 한정자 없는 정식이 더 높다({@code 0.5.6 > 0.5.6-SNAPSHOT}).
 *
 * <p>버전 문자열은 {@code versions/<버전>/} 폴더 이름이 되므로 {@link #isSafeFolderName} 을 만족해야 한다.
 */
public record Version(int[] numbers, String qualifier, String text) implements Comparable<Version> {

    private static final Pattern FORM = Pattern.compile("[vV]?([0-9]{1,9}(?:\\.[0-9]{1,9}){1,3})(?:-([A-Za-z0-9.]{1,40}))?");
    private static final Pattern FOLDER = Pattern.compile("[0-9]+(\\.[0-9]+){1,3}(-[A-Za-z0-9.]+)?");

    public static Optional<Version> parse(String s) {
        if (s == null) return Optional.empty();
        Matcher m = FORM.matcher(s.strip());
        if (!m.matches()) return Optional.empty();
        int[] nums = Arrays.stream(m.group(1).split("\\.")).mapToInt(Integer::parseInt).toArray();
        String q = m.group(2) == null ? "" : m.group(2);
        String text = m.group(1) + (q.isEmpty() ? "" : "-" + q);
        return Optional.of(new Version(nums, q, text));
    }

    /** 폴더 이름으로 써도 안전한 버전 표기인가 — {@code ../} 같은 값을 막는다. */
    public static boolean isSafeFolderName(String v) {
        return v != null && v.length() <= 64 && FOLDER.matcher(v).matches();
    }

    public boolean isRelease() {
        return qualifier.isEmpty();
    }

    @Override
    public int compareTo(Version o) {
        int n = Math.max(numbers.length, o.numbers.length);
        for (int i = 0; i < n; i++) {
            int a = i < numbers.length ? numbers[i] : 0;
            int b = i < o.numbers.length ? o.numbers[i] : 0;
            if (a != b) return Integer.compare(a, b);
        }
        if (qualifier.isEmpty() != o.qualifier.isEmpty()) return qualifier.isEmpty() ? 1 : -1;
        return qualifier.compareTo(o.qualifier);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Version v && compareTo(v) == 0;
    }

    @Override
    public int hashCode() {
        int[] trimmed = numbers;
        int len = trimmed.length;
        while (len > 1 && trimmed[len - 1] == 0) len--;
        return Arrays.hashCode(Arrays.copyOf(trimmed, len)) * 31 + qualifier.hashCode();
    }

    @Override
    public String toString() {
        return text;
    }
}
