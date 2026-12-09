package com.applauncher.supervisor;

/** supervisor 가 다른 앱에 관해 묻고 알리는 창구 — {@link AppManager} 가 구현한다(선후 관계, DESIGN §5.6). */
interface Peers {

    AppState stateOf(String id);

    boolean enabled(String id);

    /** 상태가 바뀌었다 — 이 앱에 기대는 앱들에 알린다. */
    void stateChanged(String id, AppState from, AppState to);

    /** 앱에 넘길 런처 API 주소(앱용 API). 아직 없으면 null. */
    String apiUrl();

    int logKeepDays();
}
