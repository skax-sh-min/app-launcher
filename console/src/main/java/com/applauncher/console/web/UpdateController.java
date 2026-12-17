package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherApi.Reply;
import com.applauncher.console.launcher.LauncherException;
import com.applauncher.console.launcher.Models.UpdateInfo;
import com.applauncher.console.security.Locality;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * 업데이트(확인·적용·취소)와 승인 — DESIGN §9.7 "화면 — 업데이트 · 승인 탭".
 *
 * <ul>
 *   <li>업데이트는 LAN 에서도 된다 — 이미 정한 소스의 새 버전을 적용하는 일이라서(③ 의 원칙).</li>
 *   <li>적용은 서버가 그린 확인 모달로 — 버전·릴리즈 노트·정지 확인 안내. 정지 확인을 기다리지 않음({@code force})은 따로 체크해야 한다.</li>
 *   <li><b>승인은 런처 PC 에서만</b>(③) — 런처 PC 에서 새 jar 를 서비스 계정으로 실행하게 하는 일이다. 판정은 서버가 하고, LAN 이면
 *       {@code 403 launcher-pc-only}. 앱 id 를 입력해야 한다(잘못 누르지 않게).</li>
 * </ul>
 */
@Controller
public class UpdateController {

    private static final Logger log = LoggerFactory.getLogger(UpdateController.class);
    /** 런처의 버전 이름 규칙보다 넓지 않게 — 주소에 실어 보내는 값이다. */
    static final Pattern VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.+-]{0,63}");

    private final LauncherApi api;
    private final Htmx htmx;
    private final ConsoleModel model;
    private final Locality locality;

    public UpdateController(LauncherApi api, Htmx htmx, ConsoleModel model, Locality locality) {
        this.api = api;
        this.htmx = htmx;
        this.model = model;
        this.locality = locality;
    }

    // ═════════════════════════ 업데이트 ═════════════════════════

    /** 지금 확인 — 결과가 나올 때까지(최대 35초) 기다린다. */
    @PostMapping("/apps/{id}/update/check")
    String check(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) {
        AppController.checkId(id);
        Reply r = call("/apps/" + id + "/update/check", LauncherApi.CHECK_TIMEOUT, req, res);
        if (r == null) return nothing();
        Htmx.Triggers t = htmx.triggers().appsChanged();
        if (r.status() == 202) {
            t.toast("info", "확인이 아직 끝나지 않았습니다 — 결과는 곧 화면에 보입니다");
        } else if (r.ok()) {
            Map<?, ?> u = r.body().get("update") instanceof Map<?, ?> m ? m : Map.of();
            Object err = u.get("checkError");
            if (err != null) t.toast("warning", "확인하지 못했습니다: " + err);
            else if (Boolean.TRUE.equals(u.get("available"))) t.toast("success", "새 버전 " + u.get("latest") + " 이 있습니다");
            else t.toast("info", "새 버전이 없습니다 (지금 " + u.get("current") + ")");
        } else {
            t.toast("warning", model.text(r.code(), r.message()));
        }
        t.apply(res);
        return nothing();
    }

    /** 적용 확인 모달. */
    @GetMapping("/apps/{id}/update/apply/confirm")
    String confirmApply(@PathVariable String id, @RequestParam("version") String version, Model m) {
        AppController.checkId(id);
        checkVersion(version);
        UpdateInfo u = api.update(id);
        m.addAttribute("appId", id);
        m.addAttribute("version", version);
        m.addAttribute("current", u.current());
        m.addAttribute("notes", version.equals(u.latest()) ? u.notes() : null);
        return "fragments/modals :: apply";
    }

    @PostMapping("/apps/{id}/update/apply")
    String apply(@PathVariable String id, @RequestParam("version") String version,
                 @RequestParam(name = "force", defaultValue = "false") boolean force, HttpServletRequest req, HttpServletResponse res) {
        AppController.checkId(id);
        checkVersion(version);
        String path = "/apps/" + id + "/update/apply?version=" + URLEncoder.encode(version, StandardCharsets.UTF_8) + (force ? "&force=true" : "");
        Reply r = call(path, LauncherApi.APPLY_TIMEOUT, req, res);
        if (r == null) return nothing();
        if (r.ok()) {
            htmx.triggers().toast("success", id + " 를 " + version + " 로 업데이트합니다" + (force ? " (정지 확인 없이)" : ""))
                    .appsChanged().closeModal().apply(res);
        } else {
            htmx.triggers().toast("warning", model.text(r.code(), r.message())).closeModal().apply(res);
        }
        return nothing();
    }

    /** 정지 확인을 기다리는 업데이트만 취소된다(앱을 멈춘 뒤에는 되돌림만 있다). */
    @PostMapping("/apps/{id}/update/cancel")
    String cancel(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) {
        AppController.checkId(id);
        Reply r = call("/apps/" + id + "/update/cancel", Duration.ofSeconds(10), req, res);
        if (r == null) return nothing();
        if (r.ok()) htmx.triggers().toast("success", id + " 업데이트를 취소합니다").appsChanged().apply(res);
        else htmx.triggers().toast("warning", model.text(r.code(), r.message())).appsChanged().apply(res);
        return nothing();
    }

    // ═════════════════════════ 승인 ═════════════════════════

    /**
     * 승인 — 런처 PC 에서만, 앱 id 를 입력해야. LAN 이면 런처에 보내지 않고 {@code 403} + 안내(htmx 는 오류 응답의 {@code HX-Trigger} 도 처리한다).
     */
    @PostMapping("/apps/{id}/approve")
    String approve(@PathVariable String id, @RequestParam(name = "confirm", defaultValue = "") String confirm, HttpServletRequest req,
                   HttpServletResponse res) {
        AppController.checkId(id);
        if (!locality.launcherPc(req)) {
            log.warn("{} tried to approve {} - refused: approval is for the launcher PC only", req.getRemoteAddr(), id);
            res.setStatus(HttpServletResponse.SC_FORBIDDEN);
            res.setHeader("X-Console-Code", "launcher-pc-only");
            htmx.triggers().toast("danger", model.text("launcher-pc-only", "approval is for the launcher PC only")).apply(res);
            return nothing();
        }
        if (!id.equals(confirm.strip())) {
            htmx.triggers().toast("warning", "앱 id 를 그대로 입력해야 승인됩니다").apply(res);
            return nothing();
        }
        Reply r = call("/apps/" + id + "/approve", Duration.ofSeconds(35), req, res);
        if (r == null) return nothing();
        if (r.ok()) htmx.triggers().toast("success", id + " 를 승인했습니다 — 이제 런처가 시작·재시작·업데이트할 수 있습니다").appsChanged().apply(res);
        else htmx.triggers().toast("warning", model.text(r.code(), r.message())).apply(res);
        return nothing();
    }

    // ═════════════════════════ 도우미 ═════════════════════════

    /** 런처에 보내고 로그에 남긴다. 닿지 못하면 토스트를 싣고 null. */
    private Reply call(String path, Duration timeout, HttpServletRequest req, HttpServletResponse res) {
        String actor = req.getRemoteAddr();
        try {
            Reply r = api.post(path, timeout, actor);
            log.info("{} POST {} -> {} {}", actor, path, r.status(), r.code());
            return r;
        } catch (LauncherException e) {
            htmx.triggers().toast("danger", "런처에 연결할 수 없습니다 — 아무것도 하지 않았습니다").closeModal().apply(res);
            return null;
        }
    }

    private static void checkVersion(String v) {
        if (!VERSION.matcher(v).matches()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "not a version");
    }

    private static String nothing() {
        return "fragments/common :: nothing";
    }
}
