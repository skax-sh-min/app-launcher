package com.applauncher.supervisor;

import java.util.LinkedHashMap;
import java.util.Map;

/** 관리 동작의 결과 — API 가 HTTP 상태와 JSON 본문으로 옮긴다. */
public record OpResult(int status, String code, String message, Map<String, Object> extra) {

    public static OpResult ok(String message) {
        return new OpResult(200, "ok", message, Map.of());
    }

    public static OpResult accepted(String message) {
        return new OpResult(202, "accepted", message, Map.of());
    }

    public static OpResult error(int status, String code, String message) {
        return new OpResult(status, code, message, Map.of());
    }

    public OpResult with(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>(extra);
        m.put(key, value);
        return new OpResult(status, code, message, m);
    }

    public Map<String, Object> body() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.putAll(extra);
        return m;
    }
}
