package com.applauncher.util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

/** jar 와 파일에 관한 사실 — 해시, 매니페스트, 빌드 버전. */
public final class Jars {

    private Jars() {
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code sha256sum} 형식(해시 + 공백 + 파일 이름) 또는 해시만 있는 체크섬 파일에서 해시를 읽는다. 형식이 틀리면 null. */
    public static String readChecksumFile(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) > 4096) return null;
        String text = Files.readString(file, StandardCharsets.UTF_8).strip();
        if (text.startsWith("﻿")) text = text.substring(1);
        String first = text.split("\\s+", 2)[0].toLowerCase();
        return first.matches("[0-9a-f]{64}") ? first : null;
    }

    /** jar 정보. jar 가 아니거나 열리지 않으면 {@link JarInfo#readable()} 이 false. */
    public static JarInfo inspect(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            Manifest mf = jf.getManifest();
            Attributes a = mf == null ? new Attributes() : mf.getMainAttributes();
            String buildVersion = null;
            ZipEntry bi = jf.getEntry("META-INF/build-info.properties");
            if (bi != null) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(jf.getInputStream(bi), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith("build.version=")) {
                            buildVersion = line.substring("build.version=".length()).strip();
                            break;
                        }
                    }
                }
            }
            return new JarInfo(true, a.getValue("Main-Class"), a.getValue("Start-Class"),
                    a.getValue("Implementation-Version"), buildVersion);
        } catch (IOException | SecurityException e) {
            return new JarInfo(false, null, null, null, null);
        }
    }

    public record JarInfo(boolean readable, String mainClass, String startClass, String implementationVersion,
                          String buildVersion) {
        /** 표시용 버전: build-info → Implementation-Version → null. */
        public String displayVersion() {
            if (buildVersion != null && !buildVersion.isBlank()) return buildVersion;
            if (implementationVersion != null && !implementationVersion.isBlank()) return implementationVersion;
            return null;
        }
    }
}
