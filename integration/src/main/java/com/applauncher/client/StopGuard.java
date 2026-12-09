package com.applauncher.client;

import java.util.Optional;

/**
 * 앱이 구현하는 한 가지 — "지금 멈추면 안 되는가". 업데이트 전에 런처가 정지 확인으로 묻는다(DESIGN §7.3).
 * 멈추면 안 되면 사람이 읽을 사유("문서 인덱싱 중 (3개 남음)"), 괜찮으면 빈 값. 상태를 바꾸지 않아야 하고 빨라야 한다(런처의 요청 제한은 3초).
 */
@FunctionalInterface
public interface StopGuard {

    Optional<String> busyReason();
}
