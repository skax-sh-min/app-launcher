package com.applauncher.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 릴리즈 서명 — Ed25519. 운영자가 고정한 공개키로 릴리즈의 체크섬 파일({@code <jar>.sha256})에 붙은 서명({@code <jar>.sha256.sig})을
 * 확인한다(DESIGN §7.8). 체크섬 파일이 jar 의 SHA-256 과 이름을 담으므로, 체크섬 파일의 서명이 맞고 jar 가 그 체크섬과 맞으면 jar 도
 * 서명한 사람이 내보낸 것이다. jar 전체가 아니라 작은 체크섬 파일에 서명하므로 큰 jar 를 메모리에 올리지 않는다.
 *
 * <p>OpenSSL 로 만든 키와 서명을 그대로 쓴다:
 * <pre>
 * openssl genpkey -algorithm ed25519 -out release-key.pem                 # 비밀키 — 릴리즈하는 곳에만
 * openssl pkey -in release-key.pem -pubout -out release-key.pub.pem        # 공개키 — 런처 PC 에
 * openssl pkeyutl -sign -inkey release-key.pem -rawin -in app-1.2.3.jar.sha256 -out app-1.2.3.jar.sha256.sig
 * </pre>
 * 서명 파일은 64바이트 그대로이거나 그것을 Base64 로 쓴 한 줄이다.
 */
public final class Signatures {

    private static final int ED25519_SIGNATURE = 64;
    private static final String BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String END = "-----END PUBLIC KEY-----";

    private Signatures() {
    }

    /** PEM({@code BEGIN PUBLIC KEY}) 파일의 Ed25519 공개키. 다른 형식·알고리즘이면 예외. */
    public static PublicKey readPublicKey(Path pem) throws IOException {
        String text = Files.readString(pem, StandardCharsets.US_ASCII);
        int b = text.indexOf(BEGIN);
        int e = text.indexOf(END);
        if (b < 0 || e < b) throw new IOException("not a PEM public key (expected " + BEGIN + "): " + pem);
        try {
            byte[] der = Base64.getMimeDecoder().decode(text.substring(b + BEGIN.length(), e));
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException ex) {
            throw new IOException("not an Ed25519 public key: " + pem + " (" + ex.getMessage() + ")");
        }
    }

    /** {@code data} 에 대한 서명 파일 내용이 {@code key} 로 맞는가. 형식이 틀린 서명도 거짓. */
    public static boolean verify(PublicKey key, byte[] data, byte[] signatureFile) {
        byte[] sig = signatureFile.length == ED25519_SIGNATURE ? signatureFile : fromBase64(signatureFile);
        if (sig == null || sig.length != ED25519_SIGNATURE) return false;
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(key);
            s.update(data);
            return s.verify(sig);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static byte[] fromBase64(byte[] text) {
        try {
            return Base64.getDecoder().decode(new String(text, StandardCharsets.US_ASCII).strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
