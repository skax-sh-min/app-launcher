package com.applauncher.spring;

import com.applauncher.client.Hosts;
import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherConnection;
import com.applauncher.client.LauncherLifecycle;
import com.applauncher.client.LauncherRegistration;
import com.applauncher.client.LauncherRequestGuard;
import com.applauncher.client.LauncherSettings;
import com.applauncher.client.RegistrationSettings;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;

/**
 * 준비가 끝나면(웹 서버가 열린 뒤 — 그전에 등록하면 런처의 첫 상태 확인이 실패한다) 런처에 스스로 등록한다(DESIGN §9.6). 런처가 띄운 앱
 * ({@code LAUNCHER_APP_TOKEN} 이 있다)은 이미 등록돼 있으므로 하지 않는다. 받은 토큰과 주소는 엔드포인트 보호와 {@link LauncherClient} 에 넘긴다.
 *
 * <p>포트는 Environment 의 {@code local.server.port}(실제로 열린 포트) — Boot 3·4 에서 이름이 같다. URL 은 이 PC 기준({@code 127.0.0.1})이고,
 * 다른 PC 의 런처는 호스트를 이 앱의 주소로 바꿔 적는다.
 */
public class LauncherAutoRegistration implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger LOG = Logger.getLogger(LauncherAutoRegistration.class.getName());

    private final RegistrationSettings registration;
    private final LauncherSettings settings;
    private final LauncherClient client;
    private final LauncherRequestGuard guard;
    private final AppLauncherProperties props;
    private final Environment env;
    /** 등록하면 종료 예고도 그 런처로 보낸다(DESIGN §9.8). 없을 수 있다. */
    private final LauncherLifecycle lifecycle;
    /** 진행과 결과 — 앱 화면의 [런처 접속] 버튼이 이것으로 지금 다시 묻는다(DESIGN §9.8.7). */
    private final LauncherConnection connection;
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile String launcherUrl = "";

    public LauncherAutoRegistration(RegistrationSettings registration, LauncherSettings settings, LauncherClient client,
                                    LauncherRequestGuard guard, AppLauncherProperties props, Environment env) {
        this(registration, settings, client, guard, props, env, null, new LauncherConnection());
    }

    public LauncherAutoRegistration(RegistrationSettings registration, LauncherSettings settings, LauncherClient client,
                                    LauncherRequestGuard guard, AppLauncherProperties props, Environment env, LauncherLifecycle lifecycle,
                                    LauncherConnection connection) {
        this.registration = registration;
        this.settings = settings;
        this.client = client;
        this.guard = guard;
        this.props = props;
        this.env = env;
        this.lifecycle = lifecycle;
        this.connection = connection;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!started.compareAndSet(false, true)) return;
        if (!settings.enabled()) {
            connection.markOff("turned off (app-launcher.enabled=false)");
            return;
        }
        if (!settings.token().isEmpty() || !settings.url().isEmpty()) {
            connection.markManaged("started by the launcher");                  // 런처가 띄운 앱 — 이미 등록돼 있다
            return;
        }
        LauncherRegistration.Urls urls = urls();
        LauncherRegistration r = new LauncherRegistration(registration, urls, List.of(event.getArgs()));
        String address = env.getProperty("server.address", "").strip();
        if (!r.remote() && !address.isEmpty() && Hosts.literal(address).map(a -> !a.isLoopbackAddress() && !a.isAnyLocalAddress()).orElse(false)) {
            // 이 PC 의 특정 주소에만 열려 있다 — 런처의 정지 확인·종료 요청은 127.0.0.1 로 가므로 닿지 않는다(DESIGN §4.3)
            LOG.log(Level.INFO, "[app-launcher] not registering: server.address={0} - the launcher calls the app on 127.0.0.1", address);
            connection.markOff("server.address=" + address + " - the launcher calls the app on 127.0.0.1");
            return;
        }
        launcherUrl = r.launcherUrl();
        // 런처가 이 앱을 잃으면(생존 알림에 401) 등록을 처음부터 다시 한다(DESIGN §9.8.3)
        if (lifecycle != null) lifecycle.onTokenRejected(() -> connection.lost("the launcher no longer knows this app"));
        connection.begin(r, this::accept);
    }

    /** 런처의 답 — 받아들였으면 토큰과 주소를 쓴다. */
    void accept(LauncherRegistration.Result result) {
        if (!result.accepted()) return;
        guard.useRegistration(result.token(), result.remote() ? registration.host() : null);
        client.useRegistration(result.apiUrl(), result.token(), result.appId());
        // 앱용 API 주소(apiUrl)는 앱용 API 를 쓰는 앱에만 온다 — 종료 예고는 등록한 런처 주소로
        if (lifecycle != null && !launcherUrl.isEmpty()) lifecycle.useRegistration(launcherUrl, result.token(), result.appId());
    }

    private LauncherRegistration.Urls urls() {
        Integer port = env.getProperty("local.server.port", Integer.class);
        String base = props.normalizedBasePath();
        boolean endpoints = props.isEndpointsEnabled() && port != null && port > 0;
        String root = endpoints ? "http://127.0.0.1:" + port + base : null;
        String health = !registration.healthUrl().isEmpty() ? registration.healthUrl() : root == null ? null : root + "/health";
        return new LauncherRegistration.Urls(health, root == null ? null : root + "/stop-check", root == null ? null : root + "/shutdown");
    }
}
