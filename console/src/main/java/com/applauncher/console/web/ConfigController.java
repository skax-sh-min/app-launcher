package com.applauncher.console.web;

import com.applauncher.console.launcher.LauncherApi;
import com.applauncher.console.launcher.LauncherApi.Reply;
import com.applauncher.console.launcher.LauncherException;
import com.applauncher.console.launcher.Models.ConfigView;
import com.applauncher.console.launcher.Models.KeyView;
import com.applauncher.console.security.Locality;
import com.applauncher.console.web.ConfigForms.Change;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 설정 탭의 검사·저장 — DESIGN §9.7 "설정 화면".
 *
 * <ul>
 *   <li><b>즉시 검사</b> — 칸을 바꾸면 폼 전체를 런처의 {@code dryRun} 으로 보내고, 칸마다 오류와 아래 막대("바뀐 항목 n개")를 {@code hx-swap-oob} 로
 *       다시 그린다.</li>
 *   <li><b>저장</b> — [저장…] → 바꿀 내용(키 · 지금 값 · 새 값 · 반영 시점)을 보이는 모달 → [저장] → 런처가 쓴다. 성공하면 탭을 다시 그리고 "저장했습니다"
 *       띠(재시작이 필요하면 [지금 재시작]).</li>
 *   <li><b>충돌</b> — 화면을 그린 뒤 파일이 바뀌었으면({@code etag} 가 다르다, 런처의 {@code 409 config-changed}) 저장하지 않고 "새로 읽기" 를 보인다.</li>
 *   <li><b>🔒 키는 런처 PC 에서만</b>(③) — LAN 에서 보내 오면 런처에 보내지 않고 {@code 403 launcher-pc-only}.</li>
 * </ul>
 */
@Controller
public class ConfigController {

    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);

    /** 아래 막대 — 바뀐 수, 오류 수, 충돌, 저장하면 재시작이 필요할 키. */
    public record Bar(int count, int errors, boolean conflict, List<String> restartNeeded, boolean configError) {
        public boolean canSave() {
            return !conflict && errors == 0 && (count > 0 || configError);
        }
    }

    /** 저장 뒤 띠. {@code changed} 는 런처의 응답 그대로({@code key·from·to·applies}). */
    public record Saved(List<Map<String, Object>> changed, List<String> restartNeeded, boolean added) {
    }

    /** 검사 결과 — 칸 id 별 오류(빈 글자 = 오류 없음), 칸에 붙지 않는 오류, 막대, 런처가 돌려준 변경. */
    record Checked(Map<String, String> fieldErrors, List<String> general, Bar bar, List<Map<String, Object>> changed) {
        boolean ok() {
            return bar.errors() == 0 && !bar.conflict() && general.isEmpty();
        }
    }

    private final LauncherApi api;
    private final Htmx htmx;
    private final ConsoleModel text;
    private final Locality locality;
    private final AppController apps;

    public ConfigController(LauncherApi api, Htmx htmx, ConsoleModel text, Locality locality, AppController apps) {
        this.api = api;
        this.htmx = htmx;
        this.text = text;
        this.locality = locality;
        this.apps = apps;
    }

    /** 즉시 검사 — OOB 조각만 돌려준다(폼은 {@code hx-swap="none"}). */
    @PostMapping("/apps/{id}/config/check")
    String check(@PathVariable String id, @RequestParam(name = "etag", defaultValue = "") String etag, HttpServletRequest req, Model m) {
        AppController.checkId(id);
        ConfigView v = api.config(id);
        Change c = ConfigForms.diff(v, req.getParameterMap());
        put(m, id, v, validate(id, v, etag, c, req));
        return "app/config :: check";
    }

    /** [저장…] — 검사를 통과하면 바꿀 내용을 보이는 모달, 아니면 칸마다 오류. */
    @PostMapping("/apps/{id}/config/review")
    String review(@PathVariable String id, @RequestParam(name = "etag", defaultValue = "") String etag, HttpServletRequest req,
                  HttpServletResponse res, Model m) {
        AppController.checkId(id);
        ConfigView v = api.config(id);
        Change c = ConfigForms.diff(v, req.getParameterMap());
        Checked k = validate(id, v, etag, c, req);
        if (!k.ok() || !k.bar().canSave()) {
            put(m, id, v, k);
            htmx.triggers().toast("warning", k.bar().conflict() ? "그 사이 설정 파일이 바뀌었습니다 — 새로 읽고 다시 고치세요"
                    : k.bar().count() == 0 && !k.bar().configError() ? "바뀐 것이 없습니다" : "고칠 곳이 있습니다 — 칸 밑의 오류를 보세요").apply(res);
            return "app/config :: check";
        }
        m.addAttribute("appId", id);
        m.addAttribute("etag", etag);
        m.addAttribute("set", c.set());
        m.addAttribute("remove", c.remove());
        m.addAttribute("changed", k.changed());
        m.addAttribute("restartNeeded", k.bar().restartNeeded());
        m.addAttribute("configError", k.bar().configError());
        res.setHeader("HX-Retarget", "#modal");
        res.setHeader("HX-Reswap", "innerHTML");
        return "fragments/modals :: config-diff";
    }

    /** 모달의 [저장] — 모달이 실어 보낸 변경을 그대로 쓴다(그 사이 파일이 바뀌었으면 런처가 409). */
    @PostMapping("/apps/{id}/config/save")
    String save(@PathVariable String id, @RequestParam(name = "etag", defaultValue = "") String etag, HttpServletRequest req,
                HttpServletResponse res, Model m) {
        AppController.checkId(id);
        Change c = ConfigForms.fromReview(req.getParameterMap());
        if (!c.locked().isEmpty() && !locality.launcherPc(req)) return refuseLocked(id, c, req, res);
        Reply r;
        try {
            r = api.putConfig(id, etag, c.set(), c.remove(), false, req.getRemoteAddr());
        } catch (LauncherException e) {
            htmx.triggers().toast("danger", "런처에 연결할 수 없습니다 — 저장하지 않았습니다").closeModal().apply(res);
            return "fragments/common :: nothing";
        }
        log.info("{} saved the configuration of {}: set {} remove {} -> {} {}", req.getRemoteAddr(), id, masked(c.set()).keySet(), c.remove(),
                r.status(), r.code());
        if (!r.ok()) {
            ConfigView v = api.config(id);
            put(m, id, v, fromReply(v, etag, r, false));
            htmx.triggers().toast("warning", r.status() == 409 && "config-changed".equals(r.code())
                    ? "그 사이 설정 파일이 바뀌었습니다 — 저장하지 않았습니다. 새로 읽고 다시 고치세요" : text.text(r.code(), r.message()))
                    .closeModal().apply(res);
            return "app/config :: check";
        }
        boolean added = Boolean.TRUE.equals(r.body().get("added"));
        m.addAttribute("saved", new Saved(list(r.body().get("changed")), strings(r.body().get("restartNeeded")), added));
        apps.fill(id, AppController.Tab.CONFIG, 200, false, req, m);
        m.addAttribute("bar", new Bar(0, 0, false, List.of(), false));
        res.setHeader("HX-Retarget", "#tab-content");
        res.setHeader("HX-Reswap", "outerHTML");
        htmx.triggers().toast("success", added ? id + " 의 설정이 이제 맞습니다 — 등록했습니다(중지 상태)" : id + " 설정을 저장했습니다")
                .appsChanged().closeModal().apply(res);
        return AppController.Tab.CONFIG.fragment();
    }

    // ═════════════════════════ 검사 ═════════════════════════

    private Checked validate(String id, ConfigView v, String etag, Change c, HttpServletRequest req) {
        boolean configError = "config-error".equals(v.state());
        Map<String, String> fieldErrors = emptyErrors(v);
        List<String> general = new ArrayList<>(c.problems());
        if (!v.etag().equals(etag)) {
            return new Checked(fieldErrors, general, new Bar(c.size(), 0, true, List.of(), configError), List.of());
        }
        if (!c.locked().isEmpty() && !locality.launcherPc(req)) {
            for (String k : c.locked()) fieldErrors.put(ConfigForms.id(k), "런처 PC 에서만 고칠 수 있습니다");
            return new Checked(fieldErrors, general, new Bar(c.size(), c.locked().size(), false, List.of(), configError), List.of());
        }
        if (c.size() == 0 && !configError) {
            return new Checked(fieldErrors, general, new Bar(0, general.size(), false, List.of(), false), List.of());
        }
        Reply r;
        try {
            r = api.putConfig(id, etag, c.set(), c.remove(), true, req.getRemoteAddr());
        } catch (LauncherException e) {
            general.add("런처에 연결할 수 없습니다");
            return new Checked(fieldErrors, general, new Bar(c.size(), 1, false, List.of(), configError), List.of());
        }
        Checked k = fromReply(v, etag, r, true);
        k.general().addAll(0, general);
        return new Checked(k.fieldErrors(), k.general(), new Bar(c.size(), k.bar().errors() + general.size(), k.bar().conflict(),
                k.bar().restartNeeded(), configError), k.changed());
    }

    /** 런처의 응답 → 칸마다 오류. */
    private Checked fromReply(ConfigView v, String etag, Reply r, boolean dry) {
        boolean configError = "config-error".equals(v.state());
        Map<String, String> fieldErrors = emptyErrors(v);
        List<String> general = new ArrayList<>();
        if (r.ok()) {
            return new Checked(fieldErrors, general, new Bar(0, 0, false, strings(r.body().get("restartNeeded")), configError),
                    list(r.body().get("changed")));
        }
        if (r.status() == 409 && "config-changed".equals(r.code())) {
            return new Checked(fieldErrors, general, new Bar(0, 0, true, List.of(), configError), List.of());
        }
        int errors = 0;
        if ("invalid-config".equals(r.code())) {
            for (Map<String, Object> e : list(r.body().get("errors"))) {
                Object key = e.get("key");
                String msg = String.valueOf(e.get("message"));
                if (key != null && v.key(key.toString()) != null) fieldErrors.merge(ConfigForms.id(key.toString()), msg, (a, b) -> a.isEmpty() ? b : a + "; " + b);
                else general.add(msg);
                errors++;
            }
        } else if (r.body().get("key") != null && v.key(r.body().get("key").toString()) != null) {
            fieldErrors.put(ConfigForms.id(r.body().get("key").toString()), text.text(r.code(), r.message()));
            errors = 1;
        } else {
            general.add(text.text(r.code(), r.message()));
            errors = 1;
        }
        return new Checked(fieldErrors, general, new Bar(0, errors, false, List.of(), configError), List.of());
    }

    private String refuseLocked(String id, Change c, HttpServletRequest req, HttpServletResponse res) {
        log.warn("{} tried to change {} of {} - refused: launcher PC only", req.getRemoteAddr(), c.locked(), id);
        res.setStatus(HttpServletResponse.SC_FORBIDDEN);
        res.setHeader("X-Console-Code", "launcher-pc-only");
        htmx.triggers().toast("danger", "실행 설정(" + String.join(", ", c.locked()) + ")은 런처 PC 에서만 고칠 수 있습니다").closeModal().apply(res);
        return "fragments/common :: nothing";
    }

    private static void put(Model m, String id, ConfigView v, Checked k) {
        m.addAttribute("appId", id);
        m.addAttribute("fieldErrors", k.fieldErrors());
        m.addAttribute("generalErrors", k.general());
        m.addAttribute("bar", k.bar());
        m.addAttribute("configEtag", v.etag());
        m.addAttribute("oob", true);
    }

    /** 모든 칸의 오류 자리 — 빈 글자로(지난 오류를 지운다). */
    private static Map<String, String> emptyErrors(ConfigView v) {
        Map<String, String> m = new LinkedHashMap<>();
        for (KeyView k : v.keys() == null ? List.<KeyView>of() : v.keys()) m.put(ConfigForms.id(k.key()), "");
        m.put(ConfigForms.id("newEnv"), "");
        return m;
    }

    /** 로그용 — 환경변수 값은 적지 않는다(키만 쓰지만 혹시 몰라). */
    private static Map<String, String> masked(Map<String, String> set) {
        Map<String, String> m = new LinkedHashMap<>();
        set.forEach((k, v) -> m.put(k, k.startsWith("env.") ? ConfigForms.MASK : v));
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object e : l) {
                if (e instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) l.forEach(e -> out.add(String.valueOf(e)));
        return out;
    }
}
