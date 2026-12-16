package com.applauncher.update;

import com.applauncher.app.AppLayout;
import com.applauncher.util.ConfFile;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 업데이트 전 데이터 백업과 롤백 때의 복원 — DESIGN §7.4 · §7.5. 앱이 <b>멈춘 뒤에만</b> 부른다(멈춘 앱의 파일은 복사만으로 일관된 사본이다).
 *
 * <pre>
 * &lt;backup.dir&gt;/&lt;작업 id&gt;/
 *   manifest.properties     경로마다 원래 위치 · 종류(dir/file/absent) · 저장 위치 · 짝 파일 · 파일 수 · 바이트
 *   items/&lt;n&gt;/&lt;이름&gt;       경로 n 의 사본 (짝 파일 -wal/-shm/-journal 도 같은 폴더)
 *   rejected/&lt;n&gt;/...        롤백 때 옮겨 둔 새 버전의 데이터 (두 번째 롤백 시도면 rejected-2/)
 * </pre>
 * 만드는 중에는 {@code <작업 id>.part} 이고, 다 되면 이름을 바꿔 확정한다 — 확정된 백업만 복원에 쓴다.
 */
public final class DataBackup {

    /** SQLite 등이 데이터 파일 옆에 두는 짝 파일 — 파일을 지정하면 함께 다룬다(남으면 SQLite 가 새 버전의 WAL 을 복원본 위에 재생한다). */
    static final List<String> COMPANION_SUFFIXES = List.of("-wal", "-shm", "-journal");
    private static final String PART = ".part";

    private DataBackup() {
    }

    /** 백업할 바이트 수 — 짝 파일 포함. 없는 경로는 0. */
    public static long sizeOf(List<Path> paths) throws IOException {
        long total = 0;
        for (Path p : paths) {
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> walk = Files.walk(p)) {
                    for (Path f : walk.filter(x -> Files.isRegularFile(x, LinkOption.NOFOLLOW_LINKS)).toList()) total += Files.size(f);
                }
            } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                total += Files.size(p);
                for (Path c : companions(p)) total += Files.size(c);
            }
        }
        return total;
    }

    /** {@code root} 가 있는(또는 생길) 볼륨의 쓸 수 있는 공간. */
    public static long usableSpace(Path root) throws IOException {
        Path p = root.toAbsolutePath();
        while (p != null && !Files.exists(p)) p = p.getParent();
        if (p == null) throw new IOException("no existing parent for " + root);
        FileStore store = Files.getFileStore(p);
        return store.getUsableSpace();
    }

    /** 필요한 공간 — 크기 × 1.1 + 100MB (DESIGN §7.2). */
    public static long required(long size) {
        return size + size / 10 + 100L * 1024 * 1024;
    }

    /**
     * 백업을 만든다. 실패하면 부분 사본을 지우고 예외를 던진다.
     *
     * @return 확정된 백업 폴더
     */
    public static Path create(List<Path> paths, Path root, String jobId) throws IOException {
        Path part = root.resolve(jobId + PART);
        Path done = root.resolve(jobId);
        AppLayout.deleteTree(part);
        if (Files.exists(done)) throw new IOException("backup " + done + " already exists");
        try {
            Files.createDirectories(part);
            Map<String, String> manifest = new LinkedHashMap<>();
            manifest.put("createdAt", Instant.now().toString());
            manifest.put("count", String.valueOf(paths.size()));
            for (int i = 0; i < paths.size(); i++) {
                Path src = paths.get(i);
                String n = String.valueOf(i);
                manifest.put("path." + n, src.toString());
                Path itemDir = part.resolve("items").resolve(n);
                long[] stats = {0, 0};
                if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                    manifest.put("kind." + n, "dir");
                    Path target = itemDir.resolve(name(src));
                    copyTree(src, target, stats);
                } else if (Files.exists(src, LinkOption.NOFOLLOW_LINKS)) {
                    manifest.put("kind." + n, "file");
                    Files.createDirectories(itemDir);
                    copyFile(src, itemDir.resolve(name(src)), stats);
                    List<String> comp = new ArrayList<>();
                    for (Path c : companions(src)) {
                        copyFile(c, itemDir.resolve(c.getFileName().toString()), stats);
                        comp.add(c.getFileName().toString());
                    }
                    manifest.put("companions." + n, String.join(",", comp));
                } else {
                    manifest.put("kind." + n, "absent");
                }
                manifest.put("stored." + n, "items/" + n + "/" + name(src));
                manifest.put("files." + n, String.valueOf(stats[0]));
                manifest.put("bytes." + n, String.valueOf(stats[1]));
            }
            ConfFile.write(part.resolve("manifest.properties"), manifest);
            ConfFile.moveReplacing(part, done);
            return done;
        } catch (IOException | RuntimeException e) {
            AppLayout.deleteTree(part);
            throw e instanceof IOException io ? io : new IOException(e.toString(), e);
        }
    }

    /**
     * 백업으로 되돌린다 — 경로마다 지금 있는 것(짝 파일 포함)을 {@code rejected/} 로 옮겨 두고 사본을 복사해 놓는다. {@code absent} 였던 경로는
     * 옮겨 두기만 한다. 다시 불러도 같은 결과다(이미 옮겨 둔 것은 {@code rejected-2/} 처럼 옆에 남는다).
     */
    public static void restore(Path backup, List<Path> allowedPaths) throws IOException {
        Map<String, String> m = ConfFile.readState(backup.resolve("manifest.properties"));
        if (m.isEmpty()) throw new IOException("no manifest in " + backup);
        int count = checkManifest(m, allowedPaths);
        Path rejected = freeName(backup, "rejected");
        for (int i = 0; i < count; i++) {
            String n = String.valueOf(i);
            Path target = Path.of(m.get("path." + n));
            String kind = m.getOrDefault("kind." + n, "absent");
            Path aside = rejected.resolve(n);
            // 1) 지금 있는 것을 옮겨 둔다 — 새 버전이 남긴 데이터는 원인 조사에 쓴다
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(aside);
                moveTree(target, aside.resolve(name(target)));
            }
            for (String sfx : COMPANION_SUFFIXES) {
                Path c = target.resolveSibling(target.getFileName() + sfx);
                if (Files.exists(c, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(aside);
                    moveTree(c, aside.resolve(c.getFileName().toString()));
                }
            }
            // 2) 사본을 놓는다
            Path stored = backup.resolve(m.get("stored." + n));
            long[] stats = {0, 0};
            switch (kind) {
                case "dir" -> copyTree(stored, target, stats);
                case "file" -> {
                    Files.createDirectories(target.toAbsolutePath().getParent());
                    copyFile(stored, target, stats);
                    for (String c : m.getOrDefault("companions." + n, "").split(",")) {
                        if (!c.isBlank()) copyFile(stored.resolveSibling(c), target.resolveSibling(c), stats);
                    }
                }
                default -> {
                    // absent — 없던 상태로 돌아갔다
                }
            }
        }
    }

    /**
     * 복원 전에 매니페스트를 믿을 수 있는지 본다 — 백업 폴더의 파일은 바뀌었을 수 있으므로, 복원이 옮기고 덮는 곳은 <b>지금 설정의</b>
     * {@code backup.paths} 와 그 짝 파일뿐이고 사본은 백업 폴더의 {@code items/} 안에서만 읽는다. 하나라도 어긋나면 아무것도 건드리지 않고
     * 거절한다. 경로 수를 돌려준다.
     */
    static int checkManifest(Map<String, String> m, List<Path> allowedPaths) throws IOException {
        Set<Path> allowed = new java.util.HashSet<>();
        for (Path p : allowedPaths) allowed.add(p.toAbsolutePath().normalize());
        int count;
        try {
            count = Integer.parseInt(m.getOrDefault("count", "0"));
        } catch (NumberFormatException e) {
            throw new IOException("backup manifest: count is not a number");
        }
        if (count < 0 || count > allowed.size()) {
            throw new IOException("backup manifest lists " + count + " path(s), backup.paths has " + allowed.size());
        }
        Set<Path> seen = new java.util.HashSet<>();
        for (int i = 0; i < count; i++) {
            String n = String.valueOf(i);
            String raw = m.get("path." + n);
            if (raw == null || raw.isBlank()) throw new IOException("backup manifest: path." + n + " is missing");
            Path target = Path.of(raw).toAbsolutePath().normalize();
            if (!allowed.contains(target)) {
                throw new IOException("backup manifest: " + raw + " is not in backup.paths — not restoring");
            }
            if (!seen.add(target)) throw new IOException("backup manifest: " + raw + " is listed twice");
            String kind = m.getOrDefault("kind." + n, "absent");
            if (!Set.of("dir", "file", "absent").contains(kind)) throw new IOException("backup manifest: unknown kind " + kind);
            String stored = "items/" + n + "/" + name(target);
            if (!stored.equals(m.get("stored." + n))) {
                throw new IOException("backup manifest: stored." + n + " must be " + stored);
            }
            for (String c : m.getOrDefault("companions." + n, "").split(",")) {
                if (c.isBlank()) continue;
                if (COMPANION_SUFFIXES.stream().noneMatch(sfx -> c.equals(name(target) + sfx))) {
                    throw new IOException("backup manifest: " + c + " is not a companion of " + name(target));
                }
            }
        }
        return count;
    }

    /** 확정된 백업 중 최근 {@code keep} 개와 {@code protect} 를 남기고 지운다. 끝나지 않은 {@code .part} 도 지운다. 지운 이름을 돌려준다. */
    public static List<String> prune(Path root, int keep, Set<Path> protect) throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        List<Path> done = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path d : dirs.filter(Files::isDirectory).toList()) {
                if (d.getFileName().toString().endsWith(PART)) {
                    if (AppLayout.deleteTree(d)) removed.add(d.getFileName().toString());
                } else if (Files.isRegularFile(d.resolve("manifest.properties"))) {
                    done.add(d);
                }
            }
        }
        // 만든 시각은 폴더마다 한 번만 읽는다 — 정렬 비교마다 매니페스트를 다시 읽지 않게
        Map<Path, Instant> created = new java.util.HashMap<>();
        for (Path d : done) created.put(d, createdAt(d));
        done.sort(Comparator.comparing(created::get, Comparator.reverseOrder()));
        for (int i = Math.max(1, keep); i < done.size(); i++) {
            Path d = done.get(i);
            if (protect.contains(d)) continue;
            if (AppLayout.deleteTree(d)) removed.add(d.getFileName().toString());
        }
        return removed;
    }

    /** 끝나지 않은 사본({@code <작업 id>.part})을 지운다. */
    public static void deletePartial(Path root, String jobId) {
        AppLayout.deleteTree(root.resolve(jobId + PART));
    }

    // ── 도우미 ──

    static List<Path> companions(Path file) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String sfx : COMPANION_SUFFIXES) {
            Path c = file.resolveSibling(file.getFileName() + sfx);
            if (Files.isRegularFile(c, LinkOption.NOFOLLOW_LINKS)) out.add(c);
        }
        return out;
    }

    private static String name(Path p) {
        Path f = p.getFileName();
        return f == null ? "root" : f.toString();
    }

    private static Instant createdAt(Path d) {
        try {
            String v = ConfFile.readState(d.resolve("manifest.properties")).get("createdAt");
            if (v != null) return Instant.parse(v);
            return Files.getLastModifiedTime(d).toInstant();
        } catch (IOException | RuntimeException e) {
            return Instant.EPOCH;
        }
    }

    private static Path freeName(Path dir, String base) {
        Path p = dir.resolve(base);
        for (int i = 2; Files.exists(p); i++) p = dir.resolve(base + "-" + i);
        return p;
    }

    private static void copyFile(Path src, Path dst, long[] stats) throws IOException {
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
        stats[0]++;
        if (Files.isRegularFile(dst, LinkOption.NOFOLLOW_LINKS)) stats[1] += Files.size(dst);
    }

    /** 폴더 트리 복사 — 속성·수정 시각 유지, 심볼릭 링크는 따라가지 않고 링크로. */
    private static void copyTree(Path src, Path dst, long[] stats) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path t = dst.resolve(src.relativize(dir).toString());
                Files.createDirectories(t);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                copyFile(file, dst.resolve(src.relativize(file).toString()), stats);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Path t = dst.resolve(src.relativize(dir).toString());
                Files.setLastModifiedTime(t, Files.getLastModifiedTime(dir));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 옮긴다 — 같은 볼륨이면 이름 변경, 아니면(폴더를 볼륨 너머로 옮길 수 없다) 복사 뒤 삭제. */
    private static void moveTree(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst);
        } catch (DirectoryNotEmptyException e) {
            copyTree(src, dst, new long[2]);
            if (!AppLayout.deleteTree(src)) throw new IOException("copied " + src + " aside but could not delete it");
        }
    }
}
