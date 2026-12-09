package com.applauncher.testkit;

import com.applauncher.stub.StubApp;
import com.applauncher.util.Jars;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/** {@link StubApp} 만 담은 실행 jar 를 만든다 — 버전은 {@code META-INF/build-info.properties} 의 {@code build.version}. */
public final class StubJars {

    private StubJars() {
    }

    public static Path write(Path target, String version) throws IOException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, StubApp.class.getName());
        mf.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        try (OutputStream os = Files.newOutputStream(target); JarOutputStream jar = new JarOutputStream(os, mf)) {
            jar.putNextEntry(new JarEntry("META-INF/build-info.properties"));
            jar.write(("build.version=" + version + "\n").getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
            Path classes = classDir();
            for (Path c : stubClasses(classes)) {
                String name = classes.relativize(c).toString().replace('\\', '/');
                jar.putNextEntry(new JarEntry(name));
                jar.write(Files.readAllBytes(c));
                jar.closeEntry();
            }
        }
        return target;
    }

    /** jar + 같은 이름의 {@code .sha256}(sha256sum 형식). {@code wrongChecksum} 이면 틀린 해시를 쓴다. */
    public static Path writeWithChecksum(Path target, String version, boolean wrongChecksum) throws IOException {
        write(target, version);
        String sha = wrongChecksum ? "0".repeat(64) : Jars.sha256(target);
        Files.writeString(target.resolveSibling(target.getFileName() + ".sha256"), sha + "  " + target.getFileName() + "\n");
        return target;
    }

    private static Path classDir() {
        try {
            return Path.of(StubApp.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Path> stubClasses(Path root) throws IOException {
        Path pkg = root.resolve("com/applauncher/stub");
        try (Stream<Path> s = Files.list(pkg)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".class")).toList();
        }
    }
}
