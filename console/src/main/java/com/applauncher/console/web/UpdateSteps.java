package com.applauncher.console.web;

import com.applauncher.console.launcher.Models.Job;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 진행 중인 업데이트의 단계 표시줄 — 런처 작업 기록의 {@code stage}(§7.9)를 사람이 보는 단계로 묶는다. 기록의 단계는 "그 단계까지 끝났다"는
 * 뜻이므로(예: {@code verified} = 검증까지 끝남, 다음은 준비) 지금 하는 단계는 그다음이다.
 */
public final class UpdateSteps {

    private UpdateSteps() {
    }

    public enum Status { DONE, CURRENT, TODO }

    public record Step(String label, Status status) {
        public boolean done() {
            return status == Status.DONE;
        }

        public boolean current() {
            return status == Status.CURRENT;
        }
    }

    /** 보이는 단계. */
    static final List<String> LABELS = List.of("내려받기", "검증", "준비", "정지 확인", "중지", "백업", "설치", "교체", "시험 실행");

    /** 기록의 단계 → 지금 하는 단계(LABELS 의 위치). */
    private static final Map<String, Integer> NOW = Map.ofEntries(
            Map.entry("downloading", 0), Map.entry("downloaded", 1), Map.entry("verified", 2), Map.entry("prepared", 3),
            Map.entry("waiting-stop", 3), Map.entry("stopping", 4), Map.entry("stopped", 5), Map.entry("backed-up", 6),
            Map.entry("installed", 7), Map.entry("switched", 8), Map.entry("trial", 8));

    /** 단계 표시줄 — 진행 중인 작업이 없거나 되돌리는 중이면 빈 목록. */
    public static List<Step> of(Job job) {
        if (job == null || job.stage() == null || !NOW.containsKey(job.stage())) return List.of();
        int now = NOW.get(job.stage());
        List<Step> out = new ArrayList<>();
        for (int i = 0; i < LABELS.size(); i++) {
            out.add(new Step(LABELS.get(i), i < now ? Status.DONE : i == now ? Status.CURRENT : Status.TODO));
        }
        return out;
    }

    public static boolean rollingBack(Job job) {
        return job != null && "rolling-back".equals(job.stage());
    }
}
