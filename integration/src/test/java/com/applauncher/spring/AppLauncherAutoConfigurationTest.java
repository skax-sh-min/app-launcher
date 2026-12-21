package com.applauncher.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherRegistration;
import com.applauncher.client.LauncherSettings;
import com.applauncher.client.RegistrationSettings;
import com.applauncher.client.StopGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** DESIGN §9.5 — 자동 설정이 등록하는 것, 엔드포인트의 확인 규칙, 앱의 엄한 보안 체인 아래에서도 CSRF·로그인 없이 닿는가. */
class AppLauncherAutoConfigurationTest {

    private static final String TOKEN = "a".repeat(64);

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AppLauncherAutoConfiguration.class))
            .withUserConfiguration(AppConfig.class)
            .withPropertyValues("app-launcher.url=http://127.0.0.1:7070", "app-launcher.token=" + TOKEN, "app-launcher.app-id=demo");

    /** 앱 쪽: MVC + 모든 요청에 로그인을 요구하는 체인(CSRF 켜짐) + 바쁨 판정 하나 + 종료 이벤트 기록. 종료는 실제로 하지 않는다. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class AppConfig {
        static final AtomicBoolean BUSY = new AtomicBoolean();

        @Bean
        SecurityFilterChain appChain(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(a -> a.anyRequest().authenticated()).formLogin(Customizer.withDefaults()).build();
        }

        @Bean
        StopGuard indexing() {
            return () -> BUSY.get() ? Optional.of("indexing 2 files") : Optional.empty();
        }

        @Bean
        Recorder recorder() {
            return new Recorder();
        }

        @Bean
        LauncherShutdown launcherShutdown(Recorder r) {
            return r.exits::add;
        }
    }

    static final class Recorder implements ApplicationListener<LauncherShutdownRequestedEvent> {
        final List<String> exits = new ArrayList<>();
        final List<String> events = new ArrayList<>();

        @Override
        public void onApplicationEvent(LauncherShutdownRequestedEvent e) {
            events.add(e.remoteAddress());
        }
    }

    private static MockMvc mvc(WebApplicationContext ctx) {
        return MockMvcBuilders.webAppContextSetup(ctx).apply(springSecurity()).build();
    }

    @Test
    void registersTheClientWithTheConfiguredValues() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(LauncherClient.class).hasSingleBean(LauncherEndpoints.class)
                    .hasBean(AppLauncherAutoConfiguration.SECURITY_CHAIN_BEAN);
            LauncherClient c = ctx.getBean(LauncherClient.class);
            assertThat(c.managed()).isTrue();
            assertThat(c.appId()).isEqualTo("demo");
            assertThat(ctx.getBean(LauncherSettings.class).toString()).doesNotContain(TOKEN);
        });
    }

    @Test
    void stopCheckAndShutdownPassTheAppsStrictChainWithTheTokenOnly() {
        runner.run(ctx -> {
            MockMvc mvc = mvc(ctx);
            AppConfig.BUSY.set(false);
            mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                    .andExpect(status().isOk()).andExpect(content().json("{\"ready\":true}"));
            AppConfig.BUSY.set(true);
            mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                    .andExpect(status().isOk()).andExpect(content().json("{\"ready\":false,\"reason\":\"indexing 2 files\"}"));
            AppConfig.BUSY.set(false);

            mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", TOKEN)).andExpect(status().isAccepted());
            // 다시 보내도 202 지만 종료는 한 번만 시작한다
            mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", TOKEN)).andExpect(status().isAccepted());
            mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", TOKEN)).andExpect(status().isAccepted());
            Recorder r = ctx.getBean(Recorder.class);
            assertThat(r.exits).hasSize(1);
            assertThat(r.events).containsExactly("127.0.0.1");

            // 앱의 다른 경로는 여전히 앱의 체인(로그인)이 지킨다 — base-path 아래의 다른 경로도
            mvc.perform(get("/anything")).andExpect(status().is3xxRedirection());
            mvc.perform(get("/internal/launcher/admin")).andExpect(status().is3xxRedirection());
            mvc.perform(get("/internal/launcher/stop-check/extra")).andExpect(status().is3xxRedirection());
        });
    }

    @Test
    void wrongTokenProxyOrRemoteCallersAreRefused() {
        runner.run(ctx -> {
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/internal/launcher/stop-check")).andExpect(status().isForbidden());
            mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", "b".repeat(64))).andExpect(status().isForbidden());
            mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN).header("X-Forwarded-For", "203.0.113.9"))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN).with(rq -> {
                rq.setRemoteAddr("10.0.0.5");
                return rq;
            })).andExpect(status().isForbidden());
            assertThat(ctx.getBean(Recorder.class).exits).isEmpty();
        });
    }

    @Test
    void withoutATokenTheEndpointsAnswerNotFound() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AppLauncherAutoConfiguration.class))
                .withUserConfiguration(AppConfig.class)
                .run(ctx -> {
                    assertThat(ctx.getBean(LauncherClient.class).managed()).isFalse();
                    mvc(ctx).perform(get("/internal/launcher/stop-check")).andExpect(status().isNotFound());
                });
    }

    @Test
    void basePathAndSwitchesAreHonoured() {
        runner.withPropertyValues("app-launcher.base-path=/ops/launcher/").run(ctx ->
                mvc(ctx).perform(get("/ops/launcher/stop-check").header("X-Launcher-Token", TOKEN)).andExpect(status().isOk()));
        runner.withPropertyValues("app-launcher.endpoints-enabled=false").run(ctx -> {
            assertThat(ctx).hasSingleBean(LauncherClient.class).doesNotHaveBean(LauncherEndpoints.class)
                    .doesNotHaveBean(AppLauncherAutoConfiguration.SECURITY_CHAIN_BEAN);
        });
        runner.withPropertyValues("app-launcher.enabled=false").run(ctx -> assertThat(ctx).doesNotHaveBean(LauncherClient.class));
    }

    @Test
    void healthAnswersTheLauncherWithoutATokenThroughTheAppsChain() {
        runner.run(ctx -> {
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/internal/launcher/health")).andExpect(status().isOk()).andExpect(content().json("{\"status\":\"UP\"}"));
            mvc.perform(get("/internal/launcher/health").with(rq -> {
                rq.setRemoteAddr("10.0.0.5");
                return rq;
            })).andExpect(status().isForbidden());
            mvc.perform(get("/internal/launcher/health").header("X-Forwarded-For", "203.0.113.9")).andExpect(status().isForbidden());
        });
    }

    @Test
    void aRegistrationOpensTheEndpointsForTheTokenItGot() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AppLauncherAutoConfiguration.class))
                .withUserConfiguration(AppConfig.class)
                .withPropertyValues("spring.application.name=Demo App", "app-launcher.register.host=127.0.0.1",
                        "app-launcher.register.port=7171", "app-launcher.register.github-repo=owner/demo")
                .run(ctx -> {
                    RegistrationSettings rs = ctx.getBean(RegistrationSettings.class);
                    assertThat(rs.appId()).isEqualTo("demo-app");
                    assertThat(rs.port()).isEqualTo(7171);
                    assertThat(rs.githubRepo()).isEqualTo("owner/demo");
                    MockMvc mvc = mvc(ctx);
                    // 런처로 실행되지 않았다 — 토큰이 없으면 정지 확인은 404, 상태 확인은 답한다
                    mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN)).andExpect(status().isNotFound());
                    mvc.perform(get("/internal/launcher/health")).andExpect(status().isOk());
                    ctx.getBean(LauncherAutoRegistration.class).accept(new LauncherRegistration.Result(201, "registered", "registered", null,
                            "demo-app", TOKEN, null, false, false, List.of()));
                    mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN)).andExpect(status().isOk());
                    mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", "b".repeat(64))).andExpect(status().isForbidden());
                    assertThat(ctx.getBean(LauncherClient.class).managed()).isFalse(); // apiUrl 이 없었다 — 앱용 API 없음
                });
    }

    private WebApplicationContextRunner lifecycleRunner(com.applauncher.client.LifecycleTestLauncher launcher) {
        return new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AppLauncherAutoConfiguration.class))
                .withUserConfiguration(AppConfig.class)
                .withPropertyValues("app-launcher.url=" + launcher.url(), "app-launcher.token=" + TOKEN, "app-launcher.app-id=demo");
    }

    @Test
    void closingTheReadyContextAnnouncesTheShutdownOnce() throws Exception {
        try (com.applauncher.client.LifecycleTestLauncher launcher = new com.applauncher.client.LifecycleTestLauncher()) {
            lifecycleRunner(launcher).run(ctx -> {
                assertThat(ctx).hasSingleBean(com.applauncher.client.LauncherLifecycle.class).hasSingleBean(LauncherLifecycleNotifier.class)
                        .hasSingleBean(com.applauncher.client.LauncherConnection.class);
                com.applauncher.client.LauncherConnection connection = ctx.getBean(com.applauncher.client.LauncherConnection.class);
                assertThat(connection.status().state()).isEqualTo(com.applauncher.client.LauncherConnection.State.NOT_READY);
                ready(ctx);
                // 런처가 띄운 앱(주소·토큰이 있다) — 접속할 일이 없다
                assertThat(connection.status().state()).isEqualTo(com.applauncher.client.LauncherConnection.State.MANAGED);
                assertThat(connection.status().canConnect()).isFalse();
                assertThat(launcher.requests()).isEmpty();
            });
            assertThat(launcher.requests()).hasSize(1);
            assertThat(launcher.requests().get(0)).startsWith("Bearer " + TOKEN + " | ").contains("\"event\":\"stopping\"")
                    .contains("\"reason\":\"context-closed\"");
        }
    }

    @Test
    void noNoticeBeforeReadyWhenTheLauncherAskedOrWhenTurnedOff() throws Exception {
        try (com.applauncher.client.LifecycleTestLauncher launcher = new com.applauncher.client.LifecycleTestLauncher()) {
            lifecycleRunner(launcher).run(ctx -> assertThat(ctx).hasNotFailed());          // 준비 전에 닫힘 — 기동 실패와 같다
            lifecycleRunner(launcher).run(ctx -> {
                ready(ctx);
                ctx.publishEvent(new LauncherShutdownRequestedEvent(this, "127.0.0.1"));     // 런처가 요청한 종료 — 런처가 이미 안다
            });
            lifecycleRunner(launcher).withPropertyValues("app-launcher.lifecycle.enabled=false").run(this::ready);
            assertThat(launcher.requests()).isEmpty();
        }
    }

    /** 컨텍스트를 준비 상태로 만든다 — 시험 러너는 ApplicationReadyEvent 를 내지 않는다. */
    private void ready(org.springframework.boot.test.context.assertj.AssertableWebApplicationContext ctx) {
        org.springframework.web.context.ConfigurableWebApplicationContext real = ctx.getSourceApplicationContext();
        real.publishEvent(new org.springframework.boot.context.event.ApplicationReadyEvent(new org.springframework.boot.SpringApplication(),
                new String[0], real, java.time.Duration.ZERO));
    }

    @Test
    void anAppDefinedClientWins() {
        runner.withBean("myClient", LauncherClient.class, () -> new LauncherClient(new LauncherSettings(false, "", "", "x", null)))
                .run(ctx -> assertThat(ctx.getBean(LauncherClient.class).appId()).isEqualTo("x"));
    }
}
