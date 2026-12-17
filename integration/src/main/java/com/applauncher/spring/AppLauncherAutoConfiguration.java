package com.applauncher.spring;

import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherConnection;
import com.applauncher.client.LauncherLifecycle;
import com.applauncher.client.LauncherRequestGuard;
import com.applauncher.client.LauncherSettings;
import com.applauncher.client.RegistrationSettings;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * app-launcher 연동 자동 설정 — DESIGN §9.5. 앱이 같은 타입(또는 이름)의 빈을 두면 물러난다.
 * <ul>
 *   <li>{@link LauncherSettings} · {@link LauncherClient} · {@link LauncherRequestGuard} · {@link LauncherShutdown}</li>
 *   <li>서블릿 웹 앱이면 {@link LauncherEndpoints}({@code {base-path}/stop-check}, {@code /shutdown}, {@code /health})</li>
 *   <li>{@link LauncherAutoRegistration} — 런처 밖에서 실행됐으면 준비가 끝난 뒤 런처에 스스로 등록한다(DESIGN §9.6)</li>
 *   <li>{@link LauncherLifecycle} · {@link LauncherLifecycleNotifier} — 앱이 스스로 끝날 때 런처에 종료를 미리 알린다(DESIGN §9.8)</li>
 *   <li>{@link LauncherConnection} — 자동 등록의 진행·결과와 [런처 접속](지금 다시 등록). 앱 화면의 버튼이 주입받아 쓴다(DESIGN §9.8.7)</li>
 *   <li>Spring Security 가 있으면 그 경로 전용 체인 — CSRF·세션·로그인 없이 통과시키고 확인은 엔드포인트가 한다. 앱의 체인보다 먼저 잡도록
 *       {@code app-launcher.security-order}(기본 {@code HIGHEST_PRECEDENCE + 100}).</li>
 * </ul>
 */
// 보안 체인의 @ConditionalOnBean(HttpSecurity) 이 Spring Security 자동 설정 뒤에 평가되게 — Boot 4 · Boot 3 이름 둘 다(없는 이름은 무시된다)
@AutoConfiguration(afterName = {
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration"})
@ConditionalOnProperty(prefix = "app-launcher", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AppLauncherProperties.class)
public class AppLauncherAutoConfiguration {

    public static final String SECURITY_CHAIN_BEAN = "appLauncherSecurityFilterChain";

    @Bean
    @ConditionalOnMissingBean
    public LauncherSettings launcherSettings(AppLauncherProperties props, Environment env) {
        LauncherSettings s = LauncherSettings.resolve(props.isEnabled(), props.getUrl(), props.getToken(), props.getAppId());
        if (s.appId().isEmpty()) {
            s = new LauncherSettings(s.enabled(), s.url(), s.token(), env.getProperty("spring.application.name", ""), s.appVersion());
        }
        return s;
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherClient launcherClient(LauncherSettings settings) {
        return new LauncherClient(settings);
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherRequestGuard launcherRequestGuard(LauncherSettings settings) {
        return new LauncherRequestGuard(settings);
    }

    @Bean
    @ConditionalOnMissingBean
    public RegistrationSettings launcherRegistrationSettings(AppLauncherProperties props, LauncherSettings settings) {
        AppLauncherProperties.Register r = props.getRegister();
        return RegistrationSettings.resolve(r.getEnabled(), r.getHost(), r.getPort(), props.getAppId(), r.getHealthUrl(), r.getEnv(),
                r.getGithubRepo(), r.getGithubAsset(), r.getUpdateApply(), r.getRetryInterval(), r.getRetryAttempts(), System.getenv())
                .withAppIdIfEmpty(RegistrationSettings.normalizeId(settings.appId()));
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherLifecycle launcherLifecycle(LauncherSettings settings, AppLauncherProperties props) {
        return LauncherLifecycle.of(settings, props.getLifecycle().getEnabled()).aliveInterval(props.getLifecycle().getAliveInterval());
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherLifecycleNotifier launcherLifecycleNotifier(LauncherLifecycle lifecycle) {
        return new LauncherLifecycleNotifier(lifecycle);
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherConnection launcherConnection() {
        return new LauncherConnection();
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherAutoRegistration launcherAutoRegistration(RegistrationSettings registration, LauncherSettings settings,
                                                             LauncherClient client, LauncherRequestGuard guard, AppLauncherProperties props,
                                                             Environment env, LauncherLifecycle lifecycle, LauncherConnection connection) {
        return new LauncherAutoRegistration(registration, settings, client, guard, props, env, lifecycle, connection);
    }

    @Bean
    @ConditionalOnMissingBean
    public LauncherShutdown launcherShutdown(ApplicationContext context, AppLauncherProperties props) {
        return new SpringLauncherShutdown(context, props.getShutdownDelayMillis());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(DispatcherServlet.class)
    @ConditionalOnProperty(prefix = "app-launcher", name = "endpoints-enabled", havingValue = "true", matchIfMissing = true)
    static class EndpointsConfiguration {

        @Bean
        @ConditionalOnMissingBean
        LauncherEndpoints launcherEndpoints(LauncherRequestGuard guard, org.springframework.beans.factory.ObjectProvider<com.applauncher.client.StopGuard> stopGuards,
                                            LauncherShutdown shutdown, org.springframework.context.ApplicationEventPublisher events) {
            return new LauncherEndpoints(guard, stopGuards, shutdown, events);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({SecurityFilterChain.class, HttpSecurity.class})
    @ConditionalOnBean(HttpSecurity.class)
    @ConditionalOnProperty(prefix = "app-launcher", name = "endpoints-enabled", havingValue = "true", matchIfMissing = true)
    static class SecurityConfiguration {

        @Bean(SECURITY_CHAIN_BEAN)
        @ConditionalOnMissingBean(name = SECURITY_CHAIN_BEAN)
        SecurityFilterChain appLauncherSecurityFilterChain(HttpSecurity http, AppLauncherProperties props) throws Exception {
            String base = props.normalizedBasePath();
            SecurityFilterChain chain = http
                    // 스타터의 두 엔드포인트만 — base-path 아래에 앱이 둔 다른 경로까지 열면 그 경로가 로그인 없이 공개된다.
                    // 두 엔드포인트는 이 체인 대신 LauncherRequestGuard(루프백 + 앱 토큰)가 지킨다.
                    .securityMatcher(base + "/stop-check", base + "/shutdown", base + "/health")
                    .csrf(c -> c.disable())
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .requestCache(c -> c.disable())
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
            return new OrderedChain(chain, props.getSecurityOrder());
        }
    }

    /** {@code @Order} 는 상수만 받으므로 설정 값의 순서를 {@link Ordered} 로 싣는다 — Spring Security 는 체인 빈을 이 순서로 고른다. */
    static final class OrderedChain implements SecurityFilterChain, Ordered {
        private final SecurityFilterChain delegate;
        private final int order;

        OrderedChain(SecurityFilterChain delegate, int order) {
            this.delegate = delegate;
            this.order = order;
        }

        @Override
        public boolean matches(HttpServletRequest request) {
            return delegate.matches(request);
        }

        @Override
        public List<jakarta.servlet.Filter> getFilters() {
            return delegate.getFilters();
        }

        @Override
        public int getOrder() {
            return order;
        }
    }
}
