package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherException;
import com.applauncher.console.launcher.Models.LauncherInfo;
import com.applauncher.console.security.Locality;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import org.springframework.context.MessageSource;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/** 모든 화면에 공통인 값 — 위쪽 막대(런처 PC 이름, 런처 버전·연결 상태, 접속이 어디서인지). */
@ControllerAdvice
public class ConsoleModel {

    /** 접속이 어디서인가 — 🔒 항목을 고칠 수 있는지 미리 알게. */
    public record Here(boolean loopback, boolean launcherPc) {
        public String label() {
            if (launcherPc) return "런처 PC";
            return loopback ? "런처 PC (보기 전용 — console.local-edit=false)" : "LAN";
        }
    }

    /** 위쪽 막대의 런처 정보 — 연결되지 않았으면 {@code info} 가 null. */
    public record LauncherStatus(LauncherInfo info, boolean connected) {
    }

    private final LauncherApi api;
    private final Locality locality;
    private final MessageSource messages;
    private final String pcName = pcName();
    private final String selfId = selfId();

    public ConsoleModel(LauncherApi api, Locality locality, MessageSource messages) {
        this.api = api;
        this.locality = locality;
        this.messages = messages;
    }

    @ModelAttribute("here")
    Here here(HttpServletRequest req) {
        return new Here(locality.loopback(req), locality.launcherPc(req));
    }

    @ModelAttribute("launcher")
    LauncherStatus launcher() {
        try {
            return new LauncherStatus(api.launcher(), true);
        } catch (LauncherException e) {
            return new LauncherStatus(null, false);
        }
    }

    @ModelAttribute("pcName")
    String pcName(HttpServletRequest req) {
        return pcName;
    }

    /** 콘솔 자신의 앱 id — 목록의 "이 화면" 표시와 자기 중지 확인. */
    @ModelAttribute("selfId")
    String selfId(HttpServletRequest req) {
        return selfId;
    }

    /** 런처의 거절을 한국어 문장으로 — 모르는 code 는 런처의 문장 그대로. */
    public String text(String code, String launcherMessage) {
        return messages.getMessage("launcher.error." + code, null, launcherMessage, Locale.KOREAN);
    }

    private static String pcName() {
        String n = System.getenv("COMPUTERNAME");
        if (n == null || n.isBlank()) n = System.getenv("HOSTNAME");
        if (n == null || n.isBlank()) {
            try {
                n = java.net.InetAddress.getLocalHost().getHostName();
            } catch (java.io.IOException e) {
                n = "launcher PC";
            }
        }
        return n;
    }

    private static String selfId() {
        String id = System.getenv("LAUNCHER_APP_ID");
        return id == null || id.isBlank() ? "console" : id;
    }
}
