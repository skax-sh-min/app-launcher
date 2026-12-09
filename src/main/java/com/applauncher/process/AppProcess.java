package com.applauncher.process;

import java.nio.file.Path;
import java.time.Instant;
import java.util.OptionalInt;

/**
 * 실행 중인 앱 프로세스 하나. 런처가 띄운 자식이면 {@link #process} 가 있어 종료 코드를 알 수 있고, 런처 재시작 뒤 다시 붙은(adopt)
 * 프로세스면 null 이라 종료 코드를 모른다(DESIGN §5.4).
 */
public final class AppProcess {

    private final ProcessHandle handle;
    private final Process process;
    private final Instant startInstant;
    private final Path logFile;

    AppProcess(ProcessHandle handle, Process process, Instant startInstant, Path logFile) {
        this.handle = handle;
        this.process = process;
        this.startInstant = startInstant;
        this.logFile = logFile;
    }

    public long pid() {
        return handle.pid();
    }

    public ProcessHandle handle() {
        return handle;
    }

    public boolean alive() {
        return handle.isAlive();
    }

    public boolean adopted() {
        return process == null;
    }

    public Instant startInstant() {
        return startInstant;
    }

    public Path logFile() {
        return logFile;
    }

    /** 끝났고 종료 코드를 알면 그 값. */
    public OptionalInt exitCode() {
        if (process == null || process.isAlive()) return OptionalInt.empty();
        return OptionalInt.of(process.exitValue());
    }
}
