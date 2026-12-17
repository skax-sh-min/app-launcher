package com.applauncher.console;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code console.*} — 환경변수로도 준다({@code CONSOLE_LAUNCHER_HOME} 등). DESIGN §9.7 "콘솔 설정".
 */
@ConfigurationProperties(prefix = "console")
public class ConsoleProperties {

    /** 런처 home — {@code launcher.properties} 로 관리 API 주소를 정하고 {@code launcher.token} 을 읽는다. 필수. */
    private Path launcherHome;
    /** 루프백 말고 더 열 주소들. 루프백은 늘 연다. */
    private List<String> listen = new ArrayList<>();
    /** 접속을 받는 범위 — {@code subnet}(이 PC 의 서브넷) 또는 CIDR 목록. 루프백은 늘 받는다. */
    private List<String> allow = new ArrayList<>(List.of("subnet"));
    /** {@code Host} 헤더로 받을 이름 — IP 리터럴과 {@code localhost} 는 늘 받는다. */
    private List<String> hosts = new ArrayList<>();
    /** 런처 PC(루프백)에서 실행 키 고치기·승인·가린 값 보기를 할지. false 면 루프백도 LAN 과 같다. */
    private boolean localEdit = true;

    public Path getLauncherHome() {
        return launcherHome;
    }

    public void setLauncherHome(Path launcherHome) {
        this.launcherHome = launcherHome;
    }

    public List<String> getListen() {
        return listen;
    }

    public void setListen(List<String> listen) {
        this.listen = listen;
    }

    public List<String> getAllow() {
        return allow;
    }

    public void setAllow(List<String> allow) {
        this.allow = allow;
    }

    public List<String> getHosts() {
        return hosts;
    }

    public void setHosts(List<String> hosts) {
        this.hosts = hosts;
    }

    public boolean isLocalEdit() {
        return localEdit;
    }

    public void setLocalEdit(boolean localEdit) {
        this.localEdit = localEdit;
    }
}
