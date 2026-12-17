package com.applauncher.console;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 웹 관리 화면 — DESIGN §9.7. 런처 관리 API(루프백)의 클라이언트이고, 같은 서브넷의 브라우저에 화면을 준다.
 *
 * <p>사용자 계정이 없다(로그인 없음, 결정 2026-12-17) — Spring Boot 가 만드는 기본 사용자와 그 비밀번호 로그를 끈다.
 */
@SpringBootApplication(excludeName = "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration")
@EnableConfigurationProperties(ConsoleProperties.class)
public class ConsoleApplication {

    public static void main(String[] args) {
        SpringApplication.run(ConsoleApplication.class, args);
    }
}
