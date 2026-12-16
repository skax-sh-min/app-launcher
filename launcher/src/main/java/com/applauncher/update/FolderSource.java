package com.applauncher.update;

import com.applauncher.config.AppConfig;
import com.applauncher.util.Jars;
import com.applauncher.util.Version;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 폴더 소스(폐쇄망용) — {@code update.folder.path} 에 {@code <이름>-<버전>.jar} + {@code .sha256} 을 넣으면 그중 가장 높은 정식 버전을 고른다.
 * 체크섬 파일이 없거나 형식이 틀린 jar 는 후보가 아니다. 받은 파일은 지우지 않는다(여러 서버가 같은 폴더를 볼 수 있다). DESIGN §7.3.
 */
public final class FolderSource implements UpdateSource {

    private final Path folder;
    private final Pattern pattern;
    private final String assetTemplate;
    /** 서명을 요구하는가 — 그러면 {@code .sha256.sig} 가 없는 jar 는 후보가 아니다. */
    private final boolean signed;

    public FolderSource(AppConfig cfg) {
        this.signed = cfg.update().signatureKey() != null;
        this.folder = cfg.update().folder();
        this.assetTemplate = cfg.update().folderAsset();
        this.pattern = assetPattern(assetTemplate);
    }

    /** {@code rag-agent-{version}.jar} → {@code rag-agent-(?<v>...)\.jar}. */
    static Pattern assetPattern(String template) {
        int i = template.indexOf("{version}");
        return Pattern.compile(Pattern.quote(template.substring(0, i)) + "(?<v>[0-9A-Za-z.-]+)"
                + Pattern.quote(template.substring(i + "{version}".length())));
    }

    @Override
    public Optional<Release> latest() throws IOException {
        if (!Files.isDirectory(folder)) throw new SourceException("update folder does not exist: " + folder);
        List<Release> candidates = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        try (Stream<Path> files = Files.list(folder)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String name = f.getFileName().toString();
                Matcher m = pattern.matcher(name);
                if (!m.matches()) continue;
                Optional<Version> v = Version.parse(m.group("v"));
                if (v.isEmpty() || !v.get().isRelease() || !v.get().toString().equals(m.group("v"))) continue;
                Path sha = f.resolveSibling(name + ".sha256");
                if (Jars.readChecksumFile(sha) == null) {
                    skipped.add(name + " (no valid .sha256)");
                    continue;
                }
                String sig = null;
                if (signed) {
                    Path s = Release.signatureFile(sha);
                    if (!Files.isRegularFile(s)) {
                        skipped.add(name + " (no .sha256.sig — update.signature.public-key is set)");
                        continue;
                    }
                    sig = s.toString();
                }
                candidates.add(new Release(v.get(), name, f.toString(), sha.toString(), Files.size(f), "", sig));
            }
        }
        Optional<Release> best = candidates.stream().max(Comparator.comparing(Release::version));
        if (best.isEmpty() && !skipped.isEmpty()) throw new SourceException("no usable jar: " + String.join(", ", skipped));
        return best;
    }

    @Override
    public void download(Release release, Path jarTarget, Path checksumTarget, long maxBytes) throws IOException {
        Path jar = Path.of(release.jar());
        if (!jar.toAbsolutePath().normalize().startsWith(folder.toAbsolutePath().normalize())) {
            throw new IOException("refusing a file outside the update folder: " + jar);
        }
        if (Files.size(jar) > maxBytes) throw new IOException("jar is larger than update.max-size-mb");
        Files.createDirectories(jarTarget.getParent());
        Files.copy(Path.of(release.checksum()), checksumTarget, StandardCopyOption.REPLACE_EXISTING);
        if (release.signature() != null) {
            Files.copy(Path.of(release.signature()), Release.signatureFile(checksumTarget), StandardCopyOption.REPLACE_EXISTING);
        }
        Path part = jarTarget.resolveSibling(jarTarget.getFileName() + ".part");
        Files.copy(jar, part, StandardCopyOption.REPLACE_EXISTING);
        Files.move(part, jarTarget, StandardCopyOption.REPLACE_EXISTING);
    }

    String assetTemplate() {
        return assetTemplate;
    }
}
