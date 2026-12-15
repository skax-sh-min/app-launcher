package com.applauncher.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/** API 토큰 — 32바이트 난수(16진수 64자), 파일에 둔다. 비교는 상수 시간. */
public final class Tokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Tokens() {
    }

    /** 있으면 읽고(예전 버전이 만든 파일이면 권한도 좁힌다), 없거나 형식이 틀리면 새로 만든다. */
    public static String readOrCreate(Path file) throws IOException {
        if (Files.isRegularFile(file)) {
            String t = Files.readString(file, StandardCharsets.UTF_8).strip();
            if (t.matches("[0-9a-f]{64}")) {
                restrict(file);
                return t;
            }
        }
        return create(file);
    }

    /**
     * 새 토큰을 만들어 원자적으로 바꿔 넣는다. 파일은 비어 있을 때 권한부터 좁히고 나서 토큰을 쓴다 — 쓴 뒤에 좁히면 그 사이에 다른 사용자가 읽을 수
     * 있다. 권한은 {@link FilePermissions#restrictToOwner}.
     */
    public static String create(Path file) throws IOException {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String t = HexFormat.of().formatHex(b);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        FilePermissions.restrictToOwner(tmp);
        Files.writeString(tmp, t + "\n", StandardCharsets.UTF_8);
        ConfFile.moveReplacing(tmp, file);
        return t;
    }

    /** 이미 있는 토큰 파일의 권한을 좁힌다. 못 하면(다른 계정의 파일 등) 경고만 — 토큰은 그대로 쓴다. */
    private static void restrict(Path file) {
        try {
            FilePermissions.restrictToOwner(file);
        } catch (IOException | RuntimeException e) {
            Log.warn(null, "cannot limit " + file + " to its owner (" + e + ") — protect it by hand (docs/INSTALLATION.md)");
        }
    }

    public static boolean equal(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
