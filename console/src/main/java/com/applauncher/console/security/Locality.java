package com.applauncher.console.security;

import com.applauncher.client.Hosts;
import com.applauncher.console.ConsoleProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/**
 * 접근 제어 ③ — 요청이 런처 PC 에서 왔는가. 판정은 소켓의 원격 주소가 루프백인가이다(프록시 헤더는 {@link NetworkGate} 가 이미 거절했다).
 * {@code console.local-edit=false} 면 늘 아니다 — 다른 사람도 로그인하는 런처 PC 에서 루프백을 LAN 과 같게 다룬다. DESIGN §9.7.
 *
 * <p>화면의 입력칸을 막는 것은 보이기일 뿐이다 — 실행 키 고치기·승인·가린 값 보기는 서버가 이것으로 판정한다.
 */
@Component
public class Locality {

    private final boolean localEdit;

    public Locality(ConsoleProperties props) {
        this.localEdit = props.isLocalEdit();
    }

    /** 런처 PC 에서만 하는 일을 해도 되는가. */
    public boolean launcherPc(HttpServletRequest req) {
        return localEdit && loopback(req);
    }

    /** 접속이 런처 PC(루프백)에서인가 — {@code local-edit} 와 관계없이. 화면 위쪽의 "접속" 표시용. */
    public boolean loopback(HttpServletRequest req) {
        return Hosts.literal(req.getRemoteAddr()).map(a -> a.isLoopbackAddress()).orElse(false);
    }
}
