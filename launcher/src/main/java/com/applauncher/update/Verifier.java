package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.util.Jars;
import com.applauncher.util.Version;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 받은 jar 검증 — SHA-256 = 체크섬 파일, (선택) jar 안 {@code build.version} = 릴리즈 버전, jar 가 열리고 시작 클래스가 있다.
 * DESIGN §7.1. 실패하면 사유 코드를 돌려준다(성공이면 null).
 */
public final class Verifier {

    private Verifier() {
    }

    public static String verify(AppConfig cfg, Release release, Path jar, Path checksum) throws IOException {
        String want = Jars.readChecksumFile(checksum);
        if (want == null) return "checksum-file-invalid";
        if (!want.equals(Jars.sha256(jar))) return "checksum-mismatch";
        Jars.JarInfo info = Jars.inspect(jar);
        if (!info.readable()) return "not-a-jar";
        if (info.mainClass() == null && info.startClass() == null) return "no-main-class";
        if (cfg.update().verifyBuildInfo()) {
            Optional<Version> inJar = Version.parse(info.buildVersion());
            if (inJar.isEmpty() || !inJar.get().equals(release.version())) return "build-version-mismatch";
        }
        return null;
    }
}
