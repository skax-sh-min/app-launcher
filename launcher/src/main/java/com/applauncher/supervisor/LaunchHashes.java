package com.applauncher.supervisor;

import com.applauncher.config.AppConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 프로세스를 띄울 때 쓴 실행 설정의 지문 — "재시작 필요"(DESIGN §9.7). 값마다 SHA-256 을 {@code state.properties} 에 {@code launch.<키>} 로 적고,
 * 지금 설정의 지문과 다른 키를 돌려준다. 값 그대로 적지 않는다 — {@code env.*} 에 비밀이 있을 수 있다.
 *
 * <p>키: {@code java.bin} · {@code java.opts} · {@code args} · {@code jar}(실제로 띄운 jar 경로) · {@code env.*}(전체 한 덩어리) ·
 * {@code env-file}(경로 — 내용이 바뀐 것은 알지 못한다).
 */
final class LaunchHashes {

    static final String PREFIX = "launch.";

    private LaunchHashes() {
    }

    static Map<String, String> of(AppConfig c, Path jar) {
        AppConfig.Run r = c.run();
        Map<String, String> m = new LinkedHashMap<>();
        m.put("java.bin", sha(r.javaBin() == null ? "" : r.javaBin().toString()));
        m.put("java.opts", sha(String.join("\u0000", r.javaOpts())));
        m.put("args", sha(String.join("\u0000", r.args())));
        m.put("jar", sha(jar == null ? "" : jar.toAbsolutePath().normalize().toString()));
        StringBuilder env = new StringBuilder();
        new TreeMap<>(r.env()).forEach((k, v) -> env.append(k).append('=').append(v).append('\u0000'));
        m.put("env.*", sha(env.toString()));
        m.put("env-file", sha(r.envFile() == null ? "" : r.envFile().toString()));
        return m;
    }

    /** 상태 파일에서 읽은 지문 — {@code launch.} 로 시작하는 줄. */
    static Map<String, String> fromState(Map<String, String> state) {
        Map<String, String> m = new LinkedHashMap<>();
        state.forEach((k, v) -> {
            if (k.startsWith(PREFIX) && !v.isBlank()) m.put(k.substring(PREFIX.length()), v);
        });
        return m;
    }

    /** 띄울 때와 지금이 다른 키. 띄울 때의 지문이 없는 키는 빼고 본다(옛 런처가 띄운 프로세스). */
    static List<String> differ(Map<String, String> launched, Map<String, String> now) {
        List<String> out = new ArrayList<>();
        now.forEach((k, v) -> {
            String was = launched.get(k);
            if (was != null && !was.equals(v)) out.add(k);
        });
        return out;
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
