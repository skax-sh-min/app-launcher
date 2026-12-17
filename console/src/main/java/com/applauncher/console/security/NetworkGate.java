package com.applauncher.console.security;

import com.applauncher.client.Hosts;
import com.applauncher.console.ConsoleProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 접근 제어 ① 망과 ② 의 Host·Origin 확인 — 모든 요청의 맨 앞(Spring Security 체인보다 앞, 정적 파일 포함). DESIGN §9.7 "접근 제어".
 *
 * <ol>
 *   <li><b>소켓의 원격 주소</b>가 {@code console.allow} 안인가(루프백은 늘). 밖이면 403.</li>
 *   <li>프록시 헤더가 있으면 403 — 프록시를 앞에 두면 모든 요청이 프록시 주소로 보여 범위 판정과 런처 PC 판정이 무의미해진다.</li>
 *   <li>{@code Host} 가 IP 리터럴·{@code localhost}·{@code console.hosts} 가 아니면 403 — DNS 리바인딩을 막는다. 로그인이 없는 화면이므로 이것이
 *       CSRF 토큰의 전제다(리바인딩되면 외부 페이지가 같은 출처가 되어 토큰을 읽는다).</li>
 *   <li>상태를 바꾸는 요청에 {@code Origin} 이 있으면 콘솔 자신의 출처여야 한다 — CSRF 토큰과 겹치는 두 번째 확인.</li>
 * </ol>
 */
public class NetworkGate extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(NetworkGate.class);
    static final List<String> PROXY_HEADERS = List.of("Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "X-Real-IP");
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    /** 서브넷 판정은 인터페이스 목록을 훑는다 — 주소마다 잠깐 기억한다. */
    private static final Duration SUBNET_CACHE = Duration.ofSeconds(60);
    private static final Duration LOG_GAP = Duration.ofMinutes(1);

    private final boolean subnet;
    private final List<Cidr> ranges = new ArrayList<>();
    private final Set<String> hosts;
    private final Map<InetAddress, Seen> subnetCache = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastLogged = new ConcurrentHashMap<>();

    private record Seen(boolean inSubnet, Instant at) {
    }

    public NetworkGate(ConsoleProperties props) {
        boolean sub = false;
        for (String a : props.getAllow()) {
            if (a == null || a.isBlank()) continue;
            if (a.strip().equalsIgnoreCase("subnet")) sub = true;
            else ranges.add(Cidr.parse(a));
        }
        this.subnet = sub;
        this.hosts = props.getHosts().stream().filter(h -> h != null && !h.isBlank()).map(h -> h.strip().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        InetAddress remote = Hosts.literal(req.getRemoteAddr()).orElse(null);
        if (remote == null || !allowed(remote)) {
            refuse(req, res, "outside-network", "this console answers only its own network");
            return;
        }
        for (String h : PROXY_HEADERS) {
            if (req.getHeader(h) != null) {
                refuse(req, res, "proxy", "requests through a proxy are not accepted");
                return;
            }
        }
        String host = req.getHeader("Host");
        if (host == null || !hostAllowed(hostName(host))) {
            refuse(req, res, "host", "unknown host name - open the console by its IP address or a name in console.hosts");
            return;
        }
        if (!SAFE_METHODS.contains(req.getMethod())) {
            String origin = req.getHeader("Origin");
            if (origin != null && !origin.equalsIgnoreCase(req.getScheme() + "://" + host)) {
                refuse(req, res, "origin", "requests from another site are not accepted");
                return;
            }
        }
        chain.doFilter(req, res);
    }

    boolean allowed(InetAddress a) {
        if (a.isLoopbackAddress()) return true;
        for (Cidr c : ranges) {
            if (c.contains(a)) return true;
        }
        if (!subnet) return false;
        Instant now = Instant.now();
        Seen s = subnetCache.get(a);
        if (s == null || Duration.between(s.at(), now).compareTo(SUBNET_CACHE) > 0) {
            if (subnetCache.size() > 1000) subnetCache.clear();
            s = new Seen(Hosts.classify(a) != Hosts.Where.OTHER, now);
            subnetCache.put(a, s);
        }
        return s.inSubnet();
    }

    boolean hostAllowed(String name) {
        if (name.isEmpty()) return false;
        return name.equals("localhost") || Hosts.literal(name).isPresent() || hosts.contains(name);
    }

    /** {@code Host} 헤더에서 포트를 뗀 이름 — {@code [::1]:7080} 은 {@code [::1]}. */
    static String hostName(String header) {
        String h = header.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            return close < 0 ? "" : h.substring(0, close + 1);
        }
        int colon = h.lastIndexOf(':');
        return colon < 0 ? h : h.substring(0, colon);
    }

    private void refuse(HttpServletRequest req, HttpServletResponse res, String why, String message) throws IOException {
        String key = req.getRemoteAddr() + " " + why;
        Instant now = Instant.now();
        Instant last = lastLogged.get(key);
        if (last == null || Duration.between(last, now).compareTo(LOG_GAP) > 0) {
            if (lastLogged.size() > 1000) lastLogged.clear();
            lastLogged.put(key, now);
            log.warn("refused {} {} from {} ({}) - further refusals of this kind from that address are logged once a minute",
                    req.getMethod(), req.getRequestURI(), req.getRemoteAddr(), why);
        }
        res.setStatus(HttpServletResponse.SC_FORBIDDEN);
        res.setContentType("text/plain;charset=UTF-8");
        res.setHeader("Cache-Control", "no-store");
        res.getOutputStream().write((message + "\n").getBytes(StandardCharsets.UTF_8));
    }
}
