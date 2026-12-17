package com.applauncher.console.security;

import com.applauncher.console.ConsoleProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;

/**
 * 접근 제어 ② — 인증은 없다(모든 요청 허용, 거르는 것은 {@link NetworkGate}). 이 체인이 하는 일은 CSRF(동기화 토큰, 세션에 둔다)와 응답 헤더다.
 * 연동 라이브러리의 엔드포인트 체인({@code /internal/launcher/*})이 이것보다 먼저 잡힌다. DESIGN §9.7.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * 인라인 스크립트·스타일을 쓰지 않는다 — 그래서 htmx 는 {@code allowEval=false}, {@code includeIndicatorStyles=false}. {@code img-src data:} 는
     * Bootstrap 의 CSS 안 SVG 때문.
     */
    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; "
            + "connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'";

    @Bean
    FilterRegistrationBean<NetworkGate> networkGate(ConsoleProperties props) {
        FilterRegistrationBean<NetworkGate> r = new FilterRegistrationBean<>(new NetworkGate(props));
        r.setOrder(Ordered.HIGHEST_PRECEDENCE);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    SecurityFilterChain consoleSecurityFilterChain(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .requestCache(c -> c.disable())
                .headers(h -> h
                        .contentSecurityPolicy(c -> c.policyDirectives(CSP))
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicy.NO_REFERRER)))
                .exceptionHandling(e -> e.accessDeniedHandler(SecurityConfig::denied))
                .build();
    }

    /**
     * CSRF 토큰이 맞지 않는 htmx 요청 — 콘솔이 재시작돼 세션이 사라졌다. {@code HX-Refresh} 로 페이지를 다시 읽게 한다(htmx 는 이 헤더를 상태
     * 코드보다 먼저 처리한다). 그러지 않으면 403 이 조용히 무시돼 버튼이 아무 일도 하지 않는 것처럼 보인다.
     */
    static void denied(HttpServletRequest req, HttpServletResponse res, AccessDeniedException e) throws IOException {
        boolean csrf = e instanceof CsrfException;
        log.warn("refused {} {} from {}: {}", req.getMethod(), req.getRequestURI(), req.getRemoteAddr(),
                csrf ? "missing or stale CSRF token" : e.getMessage());
        res.setStatus(HttpServletResponse.SC_FORBIDDEN);
        res.setHeader("Cache-Control", "no-store");
        if (csrf && req.getHeader("HX-Request") != null) {
            res.setHeader("HX-Refresh", "true");
            return;
        }
        res.setContentType("text/plain;charset=UTF-8");
        res.getOutputStream().write((csrf ? "the page is out of date - reload it and try again\n" : "forbidden\n").getBytes(StandardCharsets.UTF_8));
    }
}
