package com.applauncher.util;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.Optional;

/**
 * 주소가 어디에 있는가 — 이 PC(루프백 · 이 PC 의 인터페이스 주소), 이 PC 와 같은 서브넷의 다른 PC, 그 밖. 자동 등록(DESIGN §9.6)이 등록 요청의
 * 원격 주소와 원격 앱의 {@code remote.host} 를 이것으로 가른다. 이름은 풀지 않는다 — IP 리터럴만 본다(DNS 가 무엇을 돌려주든).
 */
public final class Networks {

    /** 어디에 있는가. */
    public enum Where { THIS_MACHINE, SAME_SUBNET, OTHER }

    /** 판정 방법 — 보통은 이 PC 의 네트워크 인터페이스. 시험은 다른 PC 를 흉내 내려고 바꾼다({@link #useForTests}). */
    public interface View {
        Where classify(InetAddress address);
    }

    private static final View SYSTEM = Networks::classifyBySystem;
    private static volatile View view = SYSTEM;

    private Networks() {
    }

    /** 시험용 — null 이면 이 PC 의 인터페이스로 돌아간다. */
    public static void useForTests(View v) {
        view = v == null ? SYSTEM : v;
    }

    public static Where classify(InetAddress address) {
        return view.classify(address);
    }

    /** IP 리터럴이면 그 주소, 아니면(이름 · 빈 값) 비어 있다. 대괄호로 싼 IPv6 도 받는다. DNS 를 묻지 않는다. */
    public static Optional<InetAddress> literal(String host) {
        if (host == null) return Optional.empty();
        String h = host.strip();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        int zone = h.indexOf('%');
        String bare = zone >= 0 ? h.substring(0, zone) : h;
        boolean v4 = bare.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
        boolean v6 = bare.contains(":") && bare.matches("[0-9a-fA-F.:]+");
        if (!v4 && !v6) return Optional.empty();
        if (v4) {
            for (String part : bare.split("\\.")) {
                if (Integer.parseInt(part) > 255) return Optional.empty();   // 범위 밖이면 이름으로 읽혀 DNS 로 간다 — 막는다
            }
        }
        try {
            return Optional.of(InetAddress.getByName(h));
        } catch (UnknownHostException | SecurityException e) {
            return Optional.empty();
        }
    }

    /** 리터럴 주소의 위치. 리터럴이 아니면 {@link Where#OTHER}. */
    public static Where classify(String host) {
        return literal(host).map(Networks::classify).orElse(Where.OTHER);
    }

    private static Where classifyBySystem(InetAddress a) {
        if (a.isLoopbackAddress()) return Where.THIS_MACHINE;
        if (a.isAnyLocalAddress() || a.isMulticastAddress()) return Where.OTHER;
        boolean subnet = false;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress own = ia.getAddress();
                    if (own == null) continue;
                    if (sameAddress(own, a)) return Where.THIS_MACHINE;
                    if (!ni.isLoopback() && inPrefix(own, a, ia.getNetworkPrefixLength())) subnet = true;
                }
            }
        } catch (SocketException e) {
            return Where.OTHER;
        }
        return subnet ? Where.SAME_SUBNET : Where.OTHER;
    }

    private static boolean sameAddress(InetAddress own, InetAddress a) {
        return java.util.Arrays.equals(own.getAddress(), a.getAddress());
    }

    /** {@code a} 가 {@code net}/{@code prefix} 안에 있는가. 접두사 0(전부)은 서브넷이 아닌 것으로 본다. */
    public static boolean inPrefix(InetAddress net, InetAddress a, int prefix) {
        byte[] x = net.getAddress();
        byte[] y = a.getAddress();
        if (x.length != y.length || prefix <= 0 || prefix > x.length * 8) return false;
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (x[i] != y[i]) return false;
        }
        int rest = prefix % 8;
        if (rest == 0) return true;
        int mask = (0xff << (8 - rest)) & 0xff;
        return (x[full] & mask) == (y[full] & mask);
    }
}
