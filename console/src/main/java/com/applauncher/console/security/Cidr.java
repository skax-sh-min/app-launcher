package com.applauncher.console.security;

import com.applauncher.client.Hosts;
import java.net.InetAddress;

/** {@code 192.168.0.0/24} 꼴의 주소 범위. 접두 길이가 없으면 그 주소 하나. */
record Cidr(byte[] network, int prefix) {

    static Cidr parse(String text) {
        String t = text.strip();
        int slash = t.indexOf('/');
        String host = slash < 0 ? t : t.substring(0, slash);
        InetAddress a = Hosts.literal(host).orElseThrow(() -> new IllegalArgumentException("not an IP range: '" + t + "'"));
        int max = a.getAddress().length * 8;
        int prefix = max;
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(t.substring(slash + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("not an IP range: '" + t + "'");
            }
            if (prefix < 0 || prefix > max) throw new IllegalArgumentException("prefix out of range: '" + t + "'");
        }
        return new Cidr(a.getAddress(), prefix);
    }

    boolean contains(InetAddress a) {
        byte[] y = a.getAddress();
        if (y.length != network.length) return false;
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (network[i] != y[i]) return false;
        }
        int rest = prefix % 8;
        if (rest == 0) return true;
        int mask = (0xff << (8 - rest)) & 0xff;
        return (network[full] & mask) == (y[full] & mask);
    }
}
