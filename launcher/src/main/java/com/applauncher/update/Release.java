package com.applauncher.update;

import com.applauncher.util.Version;

/**
 * 업데이트 소스가 찾은 버전 하나. {@code jar}/{@code checksum} 은 소스가 해석하는 위치(GitHub 은 URL, 폴더는 파일 경로).
 * {@code size} 는 모르면 -1.
 */
public record Release(Version version, String jarName, String jar, String checksum, long size, String notes) {
}
