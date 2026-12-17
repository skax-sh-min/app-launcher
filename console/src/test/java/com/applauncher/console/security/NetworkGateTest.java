package com.applauncher.console.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.console.ConsoleProperties;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 접근 제어 ① 과 ② 의 Host·Origin 확인 — DESIGN §9.7. */
class NetworkGateTest {

    private static NetworkGate gate(List<String> allow, List<String> hosts) {
        ConsoleProperties p = new ConsoleProperties();
        p.setAllow(allow);
        p.setHosts(hosts);
        return new NetworkGate(p);
    }

    private static int run(NetworkGate g, MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        g.doFilter(req, res, chain);
        return chain.getRequest() == null ? res.getStatus() : 0;   // 0 = 통과
    }

    private static MockHttpServletRequest req(String method, String from, String host) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, "/");
        r.setRemoteAddr(from);
        if (host != null) r.addHeader("Host", host);
        return r;
    }

    @Test
    void loopbackAndListedRangesPassOthersDoNot() throws Exception {
        NetworkGate g = gate(List.of("10.20.0.0/16", "192.168.7.7"), List.of());
        assertEquals(0, run(g, req("GET", "127.0.0.1", "127.0.0.1:7080")));
        assertEquals(0, run(g, req("GET", "10.20.3.4", "10.20.0.1:7080")));
        assertEquals(0, run(g, req("GET", "192.168.7.7", "10.20.0.1:7080")));
        assertEquals(403, run(g, req("GET", "192.168.7.8", "10.20.0.1:7080")));
        assertEquals(403, run(g, req("GET", "8.8.8.8", "10.20.0.1:7080")));
    }

    @Test
    void theSubnetRuleDoesNotTakeFarAddresses() throws Exception {
        NetworkGate g = gate(List.of("subnet"), List.of());
        assertTrue(g.allowed(InetAddress.getByName("127.0.0.1")));
        assertFalse(g.allowed(InetAddress.getByName("203.0.113.9")), "TEST-NET-3 is never this PC's subnet");
    }

    @Test
    void proxyHeadersAreRefused() throws Exception {
        NetworkGate g = gate(List.of("subnet"), List.of());
        for (String h : NetworkGate.PROXY_HEADERS) {
            MockHttpServletRequest r = req("GET", "127.0.0.1", "127.0.0.1:7080");
            r.addHeader(h, "10.0.0.1");
            assertEquals(403, run(g, r), h);
        }
    }

    @Test
    void onlyIpLiteralsLocalhostAndListedNamesAsHost() throws Exception {
        NetworkGate g = gate(List.of("subnet"), List.of("launcher-pc", "Launcher-PC.corp.local"));
        assertEquals(0, run(g, req("GET", "127.0.0.1", "localhost:7080")));
        assertEquals(0, run(g, req("GET", "127.0.0.1", "[::1]:7080")));
        assertEquals(0, run(g, req("GET", "127.0.0.1", "launcher-pc:7080")));
        assertEquals(0, run(g, req("GET", "127.0.0.1", "launcher-pc.corp.local")));
        assertEquals(403, run(g, req("GET", "127.0.0.1", "evil.example:7080")), "DNS rebinding");
        assertEquals(403, run(g, req("GET", "127.0.0.1", null)));
    }

    @Test
    void writesFromAnotherOriginAreRefused() throws Exception {
        NetworkGate g = gate(List.of("subnet"), List.of());
        MockHttpServletRequest same = req("POST", "127.0.0.1", "127.0.0.1:7080");
        same.addHeader("Origin", "http://127.0.0.1:7080");
        assertEquals(0, run(g, same));
        MockHttpServletRequest other = req("POST", "127.0.0.1", "127.0.0.1:7080");
        other.addHeader("Origin", "http://evil.example");
        assertEquals(403, run(g, other));
        MockHttpServletRequest none = req("POST", "127.0.0.1", "127.0.0.1:7080");
        assertEquals(0, run(g, none), "no Origin - the CSRF token decides");
    }

    @Test
    void hostNameDropsThePort() {
        assertEquals("[::1]", NetworkGate.hostName("[::1]:7080"));
        assertEquals("10.0.0.1", NetworkGate.hostName("10.0.0.1:7080"));
        assertEquals("pc", NetworkGate.hostName("PC"));
    }
}
