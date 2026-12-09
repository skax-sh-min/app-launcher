package com.applauncher.app;

import com.applauncher.config.AppConfig;
import com.applauncher.util.ConfFile;
import com.applauncher.util.Jars;
import com.applauncher.util.Version;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 앱 home 의 배치 — DESIGN §3.2.
 * <pre>
 * versions/&lt;v&gt;/&lt;jar.name&gt;   버전마다 자기 폴더 (실행 중인 jar 를 덮어쓰지 않는다)
 * current.txt                지금 버전 한 줄 — 교체·롤백은 이 파일 하나의 원자적 교체
 * logs/stdout-*.log          기동 1회 = 파일 1개
 * .launcher/                 런처의 상태·작업 기록·잠금
 * </pre>
 * 규칙은 RAG-Agent 런처의 {@code Layout} 에서 가져왔다: 버전 문자열은 폴더 이름이 되므로 {@link Version#isSafeFolderName} 만 받고,
 * 같은 버전 이름에 다른 내용이 들어오면 덮어쓰지 않고 실패한다.
 */
public final class AppLayout {

    private final AppConfig cfg;
    private final Path home;

    public AppLayout(AppConfig cfg) {
        this.cfg = cfg;
        this.home = cfg.home();
    }

    public Path home() {
        return home;
    }

    public Path versionsDir() {
        return home.resolve("versions");
    }

    public Path pointer() {
        return home.resolve("current.txt");
    }

    public Path logsDir() {
        return home.resolve("logs");
    }

    public Path metaDir() {
        return home.resolve(".launcher");
    }

    public Path lockFile() {
        return metaDir().resolve("lock");
    }

    public Path stateFile() {
        return metaDir().resolve("state.properties");
    }

    public Path jobFile() {
        return metaDir().resolve("update-job.properties");
    }

    public Path resultFile() {
        return metaDir().resolve("result.properties");
    }

    public Path stagingDir() {
        return metaDir().resolve("staging");
    }

    public Path appTokenFile() {
        return metaDir().resolve("app.token");
    }

    public Path jarOf(String version) {
        return versionsDir().resolve(version).resolve(cfg.run().jarFileName(version));
    }

    /** 지금 버전(포인터). 없거나 이상한 값이면 비어 있다. */
    public Optional<String> current() throws IOException {
        if (!Files.isRegularFile(pointer())) return Optional.empty();
        String v = Files.readString(pointer(), StandardCharsets.UTF_8).strip();
        return Version.isSafeFolderName(v) ? Optional.of(v) : Optional.empty();
    }

    /** 포인터를 바꾼다 — 임시 파일에 쓰고 원자적으로 이름을 바꾼다. */
    public void setCurrent(String version) throws IOException {
        if (!Version.isSafeFolderName(version)) throw new IOException("invalid version: " + version);
        Files.createDirectories(home);
        Path tmp = home.resolve("current.txt.tmp");
        Files.writeString(tmp, version + "\n", StandardCharsets.UTF_8);
        ConfFile.moveReplacing(tmp, pointer());
    }

    /** 실행할 jar — 고정 경로이거나 포인터가 가리키는 버전. 없으면 비어 있다. */
    public Optional<Path> runJar() throws IOException {
        if (cfg.fixedJar()) return Optional.of(cfg.run().jarPath());
        Optional<String> v = current();
        return v.map(this::jarOf);
    }

    /** 표시용 버전. 고정 jar 는 jar 안의 정보로, 없으면 {@code unknown}. */
    public String runVersion() throws IOException {
        if (cfg.fixedJar()) {
            String v = Files.isRegularFile(cfg.run().jarPath()) ? Jars.inspect(cfg.run().jarPath()).displayVersion() : null;
            return v == null ? "unknown" : v;
        }
        return current().orElse("none");
    }

    /**
     * {@code staged} 를 {@code versions/<version>/} 에 넣는다. 이미 같은 내용이 있으면 그대로(멱등), 다르면 실패.
     *
     * @param keepSource true 면 복사(첫 설치), false 면 옮긴다(받은 파일)
     */
    public void install(String version, Path staged, boolean keepSource) throws IOException {
        if (!Version.isSafeFolderName(version)) throw new IOException("invalid version: " + version);
        Path target = jarOf(version);
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            if (!Jars.sha256(target).equals(Jars.sha256(staged))) {
                throw new IOException("versions/" + version + " already holds a different jar");
            }
            if (!keepSource) Files.deleteIfExists(staged);
            return;
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        Files.copy(staged, part, StandardCopyOption.REPLACE_EXISTING);
        ConfFile.moveReplacing(part, target);
        if (!keepSource) Files.deleteIfExists(staged);
    }

    /** 설치된 버전들 — 최근에 설치한 것부터. */
    public List<String> installed() throws IOException {
        if (!Files.isDirectory(versionsDir())) return List.of();
        try (Stream<Path> dirs = Files.list(versionsDir())) {
            List<Path> list = new ArrayList<>(dirs.filter(Files::isDirectory)
                    .filter(d -> Version.isSafeFolderName(d.getFileName().toString())).toList());
            list.sort(Comparator.comparingLong((Path d) -> d.toFile().lastModified()).reversed());
            return list.stream().map(d -> d.getFileName().toString()).toList();
        }
    }

    /** 최근 {@code keep} 개와 {@code protect} 를 남기고 지운다. 지우기 실패는 넘어간다. 지운 목록을 돌려준다. */
    public List<String> prune(int keep, Set<String> protect) throws IOException {
        List<String> all = installed();
        List<String> removed = new ArrayList<>();
        for (int i = Math.max(1, keep); i < all.size(); i++) {
            String v = all.get(i);
            if (protect.contains(v)) continue;
            if (deleteTree(versionsDir().resolve(v))) removed.add(v);
        }
        return removed;
    }

    public static boolean deleteTree(Path dir) {
        if (!Files.exists(dir)) return true;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ── 상태 파일 ──

    public Map<String, String> readState() throws IOException {
        return ConfFile.readState(stateFile());
    }

    public void writeState(Map<String, String> state) throws IOException {
        ConfFile.write(stateFile(), state);
    }
}
