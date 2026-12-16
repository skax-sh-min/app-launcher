package com.applauncher.update;

import com.applauncher.util.Version;
import java.nio.file.Path;

/**
 * 업데이트 소스가 찾은 버전 하나. {@code jar}/{@code checksum}/{@code signature} 는 소스가 해석하는 위치(GitHub 은 URL, 폴더는 파일 경로).
 * {@code signature} 는 서명을 요구하지 않으면 null. {@code size} 는 모르면 -1.
 */
public record Release(Version version, String jarName, String jar, String checksum, long size, String notes, String signature) {

    public Release(Version version, String jarName, String jar, String checksum, long size, String notes) {
        this(version, jarName, jar, checksum, size, notes, null);
    }

    /** 체크섬 파일을 받은 자리 옆, 서명 파일을 받는 자리 — {@code <jar>.sha256.sig}. */
    public static Path signatureFile(Path checksumFile) {
        return checksumFile.resolveSibling(checksumFile.getFileName() + ".sig");
    }
}
