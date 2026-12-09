package com.applauncher.update;

import com.applauncher.config.AppConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/** 새 버전을 찾고 받는 곳 — DESIGN §7.3. 구현: {@link GithubSource}, {@link FolderSource}. */
public interface UpdateSource {

    /** 가장 높은 정식 버전. 받을 파일이 없으면 비어 있고, 그 사유는 예외로 알린다({@link SourceException}). */
    Optional<Release> latest() throws IOException;

    /** jar 와 체크섬 파일을 받는다. {@code maxBytes} 를 넘으면 실패. */
    void download(Release release, Path jarTarget, Path checksumTarget, long maxBytes) throws IOException;

    /** 확인은 됐지만 쓸 수 있는 버전이 없는 사유(첨부 파일 없음 등) — 오류로 표시한다. */
    final class SourceException extends IOException {
        public SourceException(String message) {
            super(message);
        }
    }

    static UpdateSource of(AppConfig cfg) {
        return switch (cfg.update().source()) {
            case GITHUB -> new GithubSource(cfg);
            case FOLDER -> new FolderSource(cfg);
            case NONE -> throw new IllegalStateException(cfg.id() + " has no update source");
        };
    }
}
