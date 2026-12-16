package com.applauncher.client;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 런처가 앱에 보낸 요청(정지 확인 · 정상 종료)인가 — DESIGN §7.6.
 * <ol>
 *   <li>앱 토큰이 없거나 연동이 꺼져 있으면 {@link Decision#NOT_FOUND} — 런처로 실행되지 않은 앱에 그 엔드포인트가 있다는 것조차 알리지 않는다.</li>
 *   <li>직접 연결한 쪽이 루프백이 아니거나 {@code X-Forwarded-For} 가 있으면(같은 PC 의 리버스 프록시를 거친 바깥 요청) {@link Decision#FORBIDDEN}.</li>
 *   <li>{@code X-Launcher-Token} 이 앱 토큰과 다르면(상수 시간 비교) {@link Decision#FORBIDDEN}.</li>
 * </ol>
 */
public final class LauncherRequestGuard {

    public static final String TOKEN_HEADER = "X-Launcher-Token";

    public enum Decision { ALLOW, NOT_FOUND, FORBIDDEN }

    private final LauncherSettings settings;

    public LauncherRequestGuard(LauncherSettings settings) {
        this.settings = settings;
    }

    /** 엔드포인트가 열려 있는가 — 연동이 켜져 있고 앱 토큰이 있다. */
    public boolean open() {
        return settings.enabled() && !settings.token().isEmpty();
    }

    /**
     * @param remoteAddr   직접 연결한 쪽 주소(서블릿의 {@code getRemoteAddr()} — 헤더가 아니다)
     * @param forwardedFor {@code X-Forwarded-For} 헤더 값(없으면 null)
     * @param token        {@code X-Launcher-Token} 헤더 값(없으면 null)
     */
    public Decision check(String remoteAddr, String forwardedFor, String token) {
        if (!open()) return Decision.NOT_FOUND;
        if (!isLoopback(remoteAddr) || forwardedFor != null) return Decision.FORBIDDEN;
        if (!tokenMatches(token)) return Decision.FORBIDDEN;
        return Decision.ALLOW;
    }

    /** 앱 토큰과 같은가 — 상수 시간. 앱 토큰이 없으면 언제나 거짓. */
    public boolean tokenMatches(String presented) {
        if (settings.token().isEmpty() || presented == null) return false;
        return MessageDigest.isEqual(settings.token().getBytes(StandardCharsets.UTF_8), presented.strip().getBytes(StandardCharsets.UTF_8));
    }

    /** IP 리터럴의 루프백이거나 {@code localhost}. 이름은 해석하지 않는다(DNS 가 바깥을 가리킬 수 있다). */
    public static boolean isLoopback(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT).strip();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost")) return true;
        if (!isIpLiteral(h)) return false;
        try {
            return InetAddress.getByName(h).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * IP 주소 표기인가 — 그렇지 않은 문자열을 {@link InetAddress#getByName} 에 넘기면 DNS 를 조회한다. IPv4 는 숫자와 점뿐이고, IPv6 는
     * {@code :} 가 있어야 한다. {@code cafe} · {@code deadbeef} 처럼 16진 문자로만 된 이름은 호스트 이름이다.
     */
    static boolean isIpLiteral(String h) {
        return h.matches("[0-9.]+") || (h.contains(":") && h.matches("[0-9a-f.:]+"));
    }
}
