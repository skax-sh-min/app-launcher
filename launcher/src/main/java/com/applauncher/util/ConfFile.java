package com.applauncher.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 줄 단위 {@code key=value} 파일 — 설정·상태·작업 기록이 모두 이 형식이다.
 *
 * <ul>
 *   <li>{@link java.util.Properties} 를 쓰지 않는다: 그쪽은 {@code \} 를 이스케이프로 읽어 Windows 경로 {@code C:\apps} 가 깨지고, 쓸 때 날짜 주석과
 *       이스케이프를 넣어 사람이 고친 파일과 어긋난다.</li>
 *   <li>{@code #} 로 시작하는 줄은 주석. 값 뒤의 주석은 <b>공백 + {@code #}</b> 부터다 — URL 의 {@code #fragment} 처럼 공백 없이 붙은 {@code #} 은
 *       값으로 남는다.</li>
 *   <li>UTF-8, BOM 은 읽을 때 버린다(메모장이 붙인다).</li>
 * </ul>
 */
public final class ConfFile {

    private ConfFile() {
    }

    /** 설정 파일 읽기 — 값 뒤 주석을 지운다. 같은 키가 두 번 나오면 뒤의 것이 이긴다. */
    public static Map<String, String> readConfig(Path file) throws IOException {
        return parse(Files.readAllLines(file, StandardCharsets.UTF_8), true);
    }

    /** 설정 파일 내용(글자)을 읽는다 — {@link #readConfig} 와 같은 규칙. 설정 API 가 고친 내용을 쓰기 전에 검증할 때. */
    public static Map<String, String> parseConfig(String text) {
        return parse(text.lines().toList(), true);
    }

    /** 런처가 쓴 상태 파일 읽기 — 값 뒤 주석을 해석하지 않는다(값에 {@code " #"} 가 있어도 그대로). 없으면 빈 맵. */
    public static Map<String, String> readState(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return new LinkedHashMap<>();
        return parse(Files.readAllLines(file, StandardCharsets.UTF_8), false);
    }

    /**
     * 앱의 {@code env-file}(.env) 읽기 — 비밀번호 같은 값이 잘리지 않게 설정 파일과 다르게 읽는다. {@code #} 로 시작하는 줄만 주석이고,
     * 따옴표 없는 값은 줄 끝까지 그대로다({@code PASSWORD=abc #1} 은 {@code abc #1}). 따옴표({@code "} 나 {@code '})로 시작하는 값은 닫는
     * 따옴표까지가 값이고 그 뒤는 버린다(주석을 달 수 있다). 이스케이프는 해석하지 않는다. 줄 앞의 {@code export } 는 무시한다.
     */
    public static Map<String, String> readEnvFile(Path file) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        boolean first = true;
        for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = first && raw.startsWith("﻿") ? raw.substring(1) : raw;
            first = false;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("export ")) t = t.substring("export ".length()).stripLeading();
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String key = t.substring(0, eq).strip();
            String value = t.substring(eq + 1).strip();
            if (!value.isEmpty() && (value.charAt(0) == '"' || value.charAt(0) == '\'')) {
                int close = value.indexOf(value.charAt(0), 1);
                if (close > 0) value = value.substring(1, close);
            }
            out.put(key, value);
        }
        return out;
    }

    static Map<String, String> parse(List<String> lines, boolean stripInlineComments) {
        Map<String, String> out = new LinkedHashMap<>();
        boolean first = true;
        for (String raw : lines) {
            String line = first && raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
            first = false;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String key = t.substring(0, eq).strip();
            String value = t.substring(eq + 1);
            if (stripInlineComments) value = stripComment(value);
            out.put(key, value.strip());
        }
        return out;
    }

    static String stripComment(String value) {
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && Character.isWhitespace(value.charAt(i - 1))) return value.substring(0, i);
        }
        return value.startsWith("#") ? "" : value;
    }

    /** 원자적으로 쓴다 — 임시 파일에 쓰고 이름을 바꾼다. 값에 줄바꿈이 있으면 공백으로 바꾼다(형식이 깨지지 않게). */
    public static void write(Path file, Map<String, String> values) throws IOException {
        StringBuilder sb = new StringBuilder();
        values.forEach((k, v) -> sb.append(k).append('=').append(v == null ? "" : v.replaceAll("[\\r\\n]+", " ")).append('\n'));
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        moveReplacing(tmp, file);
    }

    /**
     * 원자적 이동. 파일 시스템이 지원하지 않으면 일반 교체로.
     *
     * <p>Windows 는 대상 파일을 다른 핸들이 열고 있는 순간의 교체를 {@link AccessDeniedException} 으로 거절한다 — 상태 API 가 {@code current.txt}
     * 를 읽는 바로 그 순간에 포인터를 바꾸면 업데이트가 {@code switch-failed} 로 끝났다(시나리오 테스트가 잡았다). 읽기는 짧으므로 잠깐씩 다시 한다.
     */
    public static void moveReplacing(Path from, Path to) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                try {
                    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException e) {
                if (attempt >= MOVE_ATTEMPTS) throw e;
                try {
                    Thread.sleep(MOVE_RETRY_MILLIS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static final int MOVE_ATTEMPTS = 20;
    static final long MOVE_RETRY_MILLIS = 50;
}
