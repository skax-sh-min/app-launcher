package com.applauncher.client;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Optional;

/**
 * 런처 주소가 어디에 있는가 — 이 PC(루프백 · 이 PC 의 IP), 이 PC 와 같은 서브넷의 다른 PC, 그 밖(DESIGN §9.5, §9.6). 앱 토큰은 평문 HTTP 로
 * 오가므로 그 밖의 주소로는 보내지 않는다. 이름은 풀지 않는다 — {@code localhost} 말고는 IP 리터럴만 본다.
 */
public final class Hosts {

    public enum Where { THIS_MACHINE, SAME_SUBNET, OTHER }

    private Hosts() {
    }

    /** IP 리터럴이면 그 주소. 이름 · 범위 밖의 값이면 비어 있다(DNS 를 묻지 않는다). 대괄호로 싼 IPv6 도 받는다. */
    public static Optional<InetAddress> literal(String host) {
        if (host == null) return Optional.empty();
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        int zone = h.indexOf('%');
        String bare = zone >= 0 ? h.substring(0, zone) : h;
        boolean v4 = bare.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
        boolean v6 = bare.contains(":") && bare.matches("[0-9a-f.:]+");
        if (!v4 && !v6) return Optional.empty();
        if (v4) {
            for (String part : bare.split("\\.")) {
                if (Integer.parseInt(part) > 255) return Optional.empty();
            }
        }
        try {
            return Optional.of(InetAddress.getByName(h));
        } catch (UnknownHostException | SecurityException e) {
            return Optional.empty();
        }
    }

    /** {@code localhost} 는 이 PC, 리터럴이 아닌 이름은 {@link Where#OTHER}. */
    public static Where classify(String host) {
        if (host != null && host.strip().equalsIgnoreCase("localhost")) return Where.THIS_MACHINE;
        return literal(host).map(Hosts::classify).orElse(Where.OTHER);
    }

    /** 시험용 — 다른 PC 를 흉내 낸다. null 이면 이 PC 의 인터페이스로. */
    static volatile java.util.function.Function<InetAddress, Where> testView;

    public static Where classify(InetAddress a) {
        java.util.function.Function<InetAddress, Where> v = testView;
        if (v != null) return v.apply(a);
        if (a.isLoopbackAddress()) return Where.THIS_MACHINE;
        if (a.isAnyLocalAddress() || a.isMulticastAddress()) return Where.OTHER;
        boolean subnet = false;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress own = ia.getAddress();
                    if (own == null) continue;
                    if (Arrays.equals(own.getAddress(), a.getAddress())) return Where.THIS_MACHINE;
                    if (!ni.isLoopback() && inPrefix(own, a, ia.getNetworkPrefixLength())) subnet = true;
                }
            }
        } catch (SocketException e) {
            return Where.OTHER;
        }
        return subnet ? Where.SAME_SUBNET : Where.OTHER;
    }

    /** 같은 주소인가 — 둘 다 리터럴일 때만. */
    public static boolean same(String a, String b) {
        Optional<InetAddress> x = literal(a);
        Optional<InetAddress> y = literal(b);
        return x.isPresent() && y.isPresent() && x.get().equals(y.get());
    }

    static boolean inPrefix(InetAddress net, InetAddress a, int prefix) {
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
