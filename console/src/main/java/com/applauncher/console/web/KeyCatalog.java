package com.applauncher.console.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 설정 화면의 키 표 — 무리 · 이름 · 설명 · 입력 종류 · 🔒(런처 PC 에서만). <b>화면용일 뿐</b>이다: 기본값 · 지금 값 · 검증은 런처가 준다(기본값을 두
 * 곳에 적어 어긋나지 않게). DESIGN §9.7 "설정 화면".
 *
 * <p>모든 입력은 "비우면 기본값" 이다 — 켜고 끄기·정해진 값도 고르기 칸에 "기본값" 이 있다. 그래서 파일에 없는 키와 기본값과 같은 값을 적은 키를
 * 구분해 보인다.
 */
public final class KeyCatalog {

    private KeyCatalog() {
    }

    public enum Kind { TEXT, DURATION, INT, BOOL, CHOICE, URL }

    /** 무리 — 순서대로 보인다. */
    public enum Group {
        BASIC("기본", false),
        DEPS("선후 관계", false),
        HEALTH("상태 확인", false),
        SHUTDOWN("종료", false),
        RESTART("재시작 · 장애", false),
        STOP_CHECK("정지 확인", false),
        UPDATE_POLICY("업데이트 정책", false),
        APP_API("앱용 API", false),
        RUN("실행", true),
        ENV("환경변수", true),
        SOURCE("업데이트 소스", true),
        BACKUP("데이터 백업", true),
        HOOK("hook", true),
        FIXED("바꾸지 않음", false),
        OTHER("기타 — 런처가 모르는 키", false);

        private final String label;
        private final boolean locked;

        Group(String label, boolean locked) {
            this.label = label;
            this.locked = locked;
        }

        public String label() {
            return label;
        }

        /** 🔒 — 런처 PC 에서 무엇을 실행할지 정하는 키(③). */
        public boolean locked() {
            return locked;
        }
    }

    public record Def(String key, Group group, String label, Kind kind, List<String> choices, String help) {
    }

    private static final Map<String, Def> DEFS = new LinkedHashMap<>();

    private static void def(String key, Group g, String label, Kind kind, String help, String... choices) {
        DEFS.put(key, new Def(key, g, label, kind, List.of(choices), help));
    }

    static {
        def("enabled", Group.BASIC, "사용", Kind.BOOL, "false 면 시작 요청을 거절한다 — 돌고 있는 앱은 멈추지 않는다");
        def("start.on-launcher-start", Group.BASIC, "런처와 함께 시작", Kind.BOOL, "런처가 뜰 때 이 앱도 띄운다");

        def("depends-on", Group.DEPS, "선행 앱", Kind.TEXT, "먼저 떠 있어야 하는 앱 id — 쉼표로");
        def("depends-on.timeout", Group.DEPS, "선행 앱 대기 한도", Kind.DURATION, "예: 300s");
        def("depends-on.on-failure", Group.DEPS, "선행 앱이 죽으면", Kind.CHOICE, "ignore 그대로 · stop 멈춤 · restart 다시 시작", "ignore", "stop", "restart");

        def("health.url", Group.HEALTH, "상태 확인 주소", Kind.URL, "비우면 프로세스가 살아 있는지만 본다");
        def("health.ready-delay", Group.HEALTH, "준비 대기", Kind.DURATION, "상태 확인 주소가 없을 때 이만큼 살아 있으면 실행 중");
        def("health.startup-timeout", Group.HEALTH, "시작 한도", Kind.DURATION, "이 안에 답하지 않으면 실패로 본다");
        def("health.interval", Group.HEALTH, "확인 주기", Kind.DURATION, "예: 10s");
        def("health.timeout", Group.HEALTH, "응답 한도", Kind.DURATION, "한 번 묻는 데 기다리는 시간");
        def("health.failure-threshold", Group.HEALTH, "연속 실패 한도", Kind.INT, "이만큼 연달아 실패하면 응답 없음");
        def("health.on-failure", Group.HEALTH, "응답 없음이면", Kind.CHOICE, "restart 다시 시작 · report 알리기만", "restart", "report");

        def("shutdown.url", Group.SHUTDOWN, "정상 종료 주소", Kind.URL, "비우면 프로세스를 끝낸다");
        def("shutdown.timeout", Group.SHUTDOWN, "종료 한도", Kind.DURATION, "이 안에 끝나지 않으면 강제 종료");

        def("restart.delay", Group.RESTART, "재시작 지연", Kind.DURATION, "죽은 뒤 다시 띄우기까지");
        def("restart.crash-limit", Group.RESTART, "크래시 한도", Kind.INT, "창 안에서 이만큼 죽으면 실패로 멈춘다");
        def("restart.crash-window", Group.RESTART, "크래시 창", Kind.DURATION, "예: 300s");
        def("restart.on-clean-exit", Group.RESTART, "정상 종료도 다시 띄움", Kind.BOOL, "종료 코드 0 으로 끝나도 다시 띄운다");
        def("on-down", Group.RESTART, "앱이 죽으면", Kind.CHOICE, "restart 다시 띄움 · pause 감시를 멈추고 다시 알림을 기다림", "restart", "pause");

        def("stop-check.url", Group.STOP_CHECK, "정지 확인 주소", Kind.URL, "업데이트 전에 지금 멈춰도 되는지 묻는다");
        def("stop-check.interval", Group.STOP_CHECK, "묻는 주기", Kind.DURATION, "예: 10s");
        def("stop-check.timeout", Group.STOP_CHECK, "기다림 한도", Kind.DURATION, "0 이면 무제한");

        def("update.check", Group.UPDATE_POLICY, "확인 주기", Kind.TEXT, "manual · interval:6h · cron:0 9 * * *");
        def("update.apply", Group.UPDATE_POLICY, "적용", Kind.CHOICE, "manual 사람이 · auto 새 버전이 있으면 바로", "manual", "auto");
        def("update.keep-versions", Group.UPDATE_POLICY, "남길 버전 수", Kind.INT, "versions/ 에 남길 개수");
        def("update.max-size-mb", Group.UPDATE_POLICY, "내려받기 한도 (MB)", Kind.INT, "");

        def("app-api.enabled", Group.APP_API, "앱용 API", Kind.BOOL, "앱이 앱 토큰으로 런처를 부를 수 있다");
        def("app-api.allow-check", Group.APP_API, "앱이 업데이트 확인", Kind.BOOL, "");
        def("app-api.allow-apply", Group.APP_API, "앱이 업데이트 적용", Kind.BOOL, "");
        def("app-api.allow-restart", Group.APP_API, "앱이 자기 재시작", Kind.BOOL, "");

        def("java.bin", Group.RUN, "java", Kind.TEXT, "비우면 런처의 java");
        def("java.opts", Group.RUN, "java 옵션", Kind.TEXT, "예: -Xmx2g -Dfile.encoding=UTF-8");
        def("args", Group.RUN, "인자", Kind.TEXT, "앱에 넘기는 인자");
        def("jar.name", Group.RUN, "jar 이름", Kind.TEXT, "{version} 이 들어간 이름");
        def("jar.path", Group.RUN, "고정 jar 경로", Kind.TEXT, "업데이트를 쓰지 않는 앱만");
        def("env-file", Group.RUN, ".env 파일", Kind.TEXT, "경로 — 내용이 바뀐 것은 런처가 알지 못한다");

        def("update.source", Group.SOURCE, "소스", Kind.CHOICE, "none 쓰지 않음 · github · folder", "none", "github", "folder");
        def("update.github.repo", Group.SOURCE, "GitHub 저장소", Kind.TEXT, "owner/name");
        def("update.github.asset", Group.SOURCE, "GitHub 첨부 파일", Kind.TEXT, "{version} 이 들어간 이름");
        def("update.github.token-env", Group.SOURCE, "토큰 환경변수 이름", Kind.TEXT, "런처의 환경변수 이름(값이 아니다)");
        def("update.github.api-base", Group.SOURCE, "API 주소", Kind.URL, "");
        def("update.github.download-hosts", Group.SOURCE, "내려받기 호스트", Kind.TEXT, "쉼표로 — *.domain 가능");
        def("update.folder.path", Group.SOURCE, "폴더", Kind.TEXT, "");
        def("update.folder.asset", Group.SOURCE, "폴더의 파일 이름", Kind.TEXT, "{version} 이 들어간 이름");
        def("update.signature.public-key", Group.SOURCE, "서명 공개키", Kind.TEXT, "PEM 파일 경로");
        def("update.verify.build-info", Group.SOURCE, "build-info 확인", Kind.BOOL, "");

        def("backup.paths", Group.BACKUP, "백업할 경로", Kind.TEXT, "쉼표로");
        def("backup.keep", Group.BACKUP, "남길 백업 수", Kind.INT, "");
        def("backup.dir", Group.BACKUP, "백업 폴더", Kind.TEXT, "");

        def("hook.pre-update", Group.HOOK, "업데이트 전", Kind.TEXT, "cmd: · builtin:");
        def("hook.post-update", Group.HOOK, "업데이트 뒤", Kind.TEXT, "");
        def("hook.rollback", Group.HOOK, "되돌릴 때", Kind.TEXT, "");
        def("hook.timeout", Group.HOOK, "hook 한도", Kind.DURATION, "");

        for (String k : List.of("id", "home", "origin", "approved", "run.type", "remote.host", "remote.home")) {
            def(k, Group.FIXED, k, Kind.TEXT, "");
        }
    }

    /** 원격 앱(run.type=remote)에 쓸 수 없는 키 — 런처의 규칙과 같다(§9.6). {@code env.*} 도. */
    static final Set<String> NOT_FOR_REMOTE = Set.of("java.bin", "java.opts", "args", "jar.name", "jar.path", "env-file",
            "stop-check.url", "stop-check.interval", "stop-check.timeout", "backup.paths", "backup.keep", "backup.dir",
            "hook.pre-update", "hook.post-update", "hook.rollback", "hook.timeout",
            "depends-on", "depends-on.timeout", "depends-on.on-failure");

    public static Def def(String key) {
        if (DEFS.containsKey(key)) return DEFS.get(key);
        if (key.startsWith("env.")) return new Def(key, Group.ENV, key.substring(4), Kind.TEXT, List.of(), "");
        return new Def(key, Group.OTHER, key, Kind.TEXT, List.of(), "");
    }

    /** 🔒 — LAN 에서 바꾸면 403(③). */
    public static boolean locked(String key) {
        return def(key).group().locked();
    }

    public static boolean forRemote(String key) {
        return !NOT_FOR_REMOTE.contains(key) && !key.startsWith("env.");
    }

    public static List<Def> all() {
        return new ArrayList<>(DEFS.values());
    }
}
