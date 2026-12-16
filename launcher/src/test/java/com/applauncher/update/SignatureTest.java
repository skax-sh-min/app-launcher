package com.applauncher.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.config.ConfigException;
import com.applauncher.testkit.StubJars;
import com.applauncher.util.Signatures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 릴리즈 서명(DESIGN §7.8) — 고정한 Ed25519 공개키로 {@code <jar>.sha256.sig} 를 확인한다. */
class SignatureTest {

    @TempDir
    Path tmp;

    private KeyPair keys;
    private Path pub;
    private Path drop;

    @BeforeEach
    void setUp() throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        pub = tmp.resolve("release-key.pub.pem");
        Files.writeString(pub, pem("PUBLIC KEY", keys.getPublic().getEncoded()));
        drop = Files.createDirectories(tmp.resolve("drop"));
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private AppConfig cfg(String keyFile) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "app");
        m.put("home", tmp.resolve("home").toString().replace('\\', '/'));
        m.put("health.url", "http://127.0.0.1:1/health");
        m.put("update.source", "folder");
        m.put("update.folder.path", drop.toString().replace('\\', '/'));
        if (keyFile != null) m.put("update.signature.public-key", keyFile);
        return AppConfigParser.parse(m, "app", tmp).config();
    }

    private byte[] sign(Path file) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(keys.getPrivate());
        s.update(Files.readAllBytes(file));
        return s.sign();
    }

    @Test
    void aSignedReleaseIsAcceptedAndAWrongOrMissingSignatureIsNot() throws Exception {
        AppConfig cfg = cfg(pub.toString().replace('\\', '/'));
        Path jar = StubJars.writeWithChecksum(drop.resolve("app-1.1.0.jar"), "1.1.0", false);
        Path sha = drop.resolve("app-1.1.0.jar.sha256");

        // 서명이 없으면 후보가 아니다
        UpdateSource.SourceException none = assertThrows(UpdateSource.SourceException.class, () -> new FolderSource(cfg).latest());
        assertTrue(none.getMessage().contains(".sha256.sig"), none.getMessage());

        Files.write(Release.signatureFile(sha), sign(sha));
        Release r = new FolderSource(cfg).latest().orElseThrow();
        assertNotNull(r.signature());
        Path staging = Files.createDirectories(tmp.resolve("staging"));
        Path sJar = staging.resolve(r.jarName());
        Path sSha = staging.resolve(r.jarName() + ".sha256");
        new FolderSource(cfg).download(r, sJar, sSha, 1 << 26);
        assertNull(Verifier.verify(cfg, r, sJar, sSha), "a good raw signature");

        // Base64 한 줄로 적은 서명도 받는다
        Files.writeString(Release.signatureFile(sSha), Base64.getEncoder().encodeToString(sign(sha)) + "\n");
        assertNull(Verifier.verify(cfg, r, sJar, sSha), "a good base64 signature");

        // 다른 키의 서명 · 다른 내용의 서명
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(other.getPrivate());
        s.update(Files.readAllBytes(sSha));
        Files.write(Release.signatureFile(sSha), s.sign());
        assertEquals("signature-invalid", Verifier.verify(cfg, r, sJar, sSha));

        // 체크섬 파일을 바꿔치기하면(다른 jar 를 가리키게) 서명이 맞지 않는다
        Files.write(Release.signatureFile(sSha), sign(sha));
        Files.writeString(sSha, "0".repeat(64) + "  app-1.1.0.jar\n");
        assertEquals("signature-invalid", Verifier.verify(cfg, r, sJar, sSha));

        Files.copy(sha, sSha, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.delete(Release.signatureFile(sSha));
        assertEquals("signature-missing", Verifier.verify(cfg, r, sJar, sSha));

        // 키를 설정하지 않은 앱은 서명을 보지 않는다
        assertNull(Verifier.verify(cfg(null), r, sJar, sSha));
    }

    @Test
    void aKeyThatCannotBeReadIsAConfigError() throws Exception {
        Path garbage = Files.writeString(tmp.resolve("garbage.pem"), "not a key");
        Path priv = Files.writeString(tmp.resolve("private.pem"), pem("PRIVATE KEY", keys.getPrivate().getEncoded()));
        Path rsa = Files.writeString(tmp.resolve("rsa.pem"),
                pem("PUBLIC KEY", KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic().getEncoded()));
        for (Path p : List.of(garbage, priv, rsa, tmp.resolve("missing.pem"))) {
            ConfigException e = assertThrows(ConfigException.class, () -> cfg(p.toString().replace('\\', '/')));
            assertTrue(String.join("|", e.problems()).contains("update.signature.public-key"), e.problems().toString());
        }
    }

    @Test
    void keysAndSignaturesMadeWithOpensslAreAccepted() throws Exception {
        Assumptions.assumeTrue(run(tmp, "openssl", "version") == 0, "openssl is not on PATH");
        assertEquals(0, run(tmp, "openssl", "genpkey", "-algorithm", "ed25519", "-out", "k.pem"));
        assertEquals(0, run(tmp, "openssl", "pkey", "-in", "k.pem", "-pubout", "-out", "k.pub.pem"));
        Path sha = Files.writeString(tmp.resolve("app-1.1.0.jar.sha256"), "a".repeat(64) + "  app-1.1.0.jar\n");
        assertEquals(0, run(tmp, "openssl", "pkeyutl", "-sign", "-inkey", "k.pem", "-rawin", "-in", sha.getFileName().toString(),
                "-out", "app-1.1.0.jar.sha256.sig"));
        assertTrue(Signatures.verify(Signatures.readPublicKey(tmp.resolve("k.pub.pem")), Files.readAllBytes(sha),
                Files.readAllBytes(tmp.resolve("app-1.1.0.jar.sha256.sig"))));
    }

    private static int run(Path dir, String... cmd) throws Exception {
        try {
            Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            return p.exitValue();
        } catch (java.io.IOException e) {
            return -1;
        }
    }
}
