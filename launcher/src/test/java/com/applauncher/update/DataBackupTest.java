package com.applauncher.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.applauncher.util.ConfFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** DESIGN §7.4 · §7.5 — 백업을 만들고, 새 버전이 바꾼 것을 되돌리고, 오래된 백업을 정리한다. */
class DataBackupTest {

    @TempDir
    Path tmp;

    private Path write(Path p, String text) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    @Test
    void createsAManifestAndRestoresFilesDirsCompanionsAndAbsentPaths() throws Exception {
        Path db = write(tmp.resolve("data/app.db"), "good db");
        write(tmp.resolve("data/app.db-wal"), "good wal");
        Path conv = tmp.resolve("data/converted");
        write(conv.resolve("a.md"), "A");
        write(conv.resolve("sub/b.md"), "B");
        Path later = tmp.resolve("data/later.txt");                    // 백업 때는 없다
        Path root = tmp.resolve("backups");

        assertEquals(7 + 8 + 1 + 1, DataBackup.sizeOf(List.of(db, conv, later)), "db + wal + both md files");
        Path b = DataBackup.create(List.of(db, conv, later), root, "1.1.0-20261209090000");
        assertEquals(root.resolve("1.1.0-20261209090000"), b);
        assertFalse(Files.exists(root.resolve("1.1.0-20261209090000.part")));
        Map<String, String> m = ConfFile.readState(b.resolve("manifest.properties"));
        assertEquals("3", m.get("count"));
        assertEquals("file", m.get("kind.0"));
        assertEquals("app.db-wal", m.get("companions.0"));
        assertEquals("dir", m.get("kind.1"));
        assertEquals("2", m.get("files.1"));
        assertEquals("absent", m.get("kind.2"));

        // 새 버전이 데이터를 바꿨다: 덮어쓰기 · 짝 파일 · 새 파일 · 지운 파일 · 없던 경로 생성
        Files.writeString(db, "broken db");
        Files.delete(tmp.resolve("data/app.db-wal"));
        write(tmp.resolve("data/app.db-shm"), "new shm");
        Files.delete(conv.resolve("sub/b.md"));
        write(conv.resolve("new.md"), "N");
        write(later, "made by the new version");

        DataBackup.restore(b, List.of(db, conv, later));
        assertEquals("good db", Files.readString(db));
        assertEquals("good wal", Files.readString(tmp.resolve("data/app.db-wal")));
        assertFalse(Files.exists(tmp.resolve("data/app.db-shm")), "a companion the backup did not have is moved aside");
        assertEquals("B", Files.readString(conv.resolve("sub/b.md")));
        assertFalse(Files.exists(conv.resolve("new.md")));
        assertFalse(Files.exists(later), "a path that did not exist is gone again");
        // 새 버전의 데이터는 지우지 않고 옮겨 둔다
        assertEquals("broken db", Files.readString(b.resolve("rejected/0/app.db")));
        assertEquals("new shm", Files.readString(b.resolve("rejected/0/app.db-shm")));
        assertEquals("N", Files.readString(b.resolve("rejected/1/converted/new.md")));
        assertEquals("made by the new version", Files.readString(b.resolve("rejected/2/later.txt")));

        // 다시 불러도 결과는 같고, 앞의 rejected 는 덮지 않는다
        DataBackup.restore(b, List.of(db, conv, later));
        assertEquals("good db", Files.readString(db));
        assertTrue(Files.isDirectory(b.resolve("rejected-2")));
        assertEquals("broken db", Files.readString(b.resolve("rejected/0/app.db")));
    }

    @Test
    void restoreRefusesAManifestThatPointsOutsideBackupPaths() throws Exception {
        Path data = write(tmp.resolve("data/app.db"), "good db");
        Path other = write(tmp.resolve("elsewhere/secret.txt"), "must stay");
        Path root = tmp.resolve("backups");
        Path b = DataBackup.create(List.of(data), root, "job");
        Path manifest = b.resolve("manifest.properties");
        Map<String, String> original = ConfFile.readState(manifest);
        Files.writeString(data, "new db");

        // 다른 곳을 가리키게 바꾼 매니페스트 — 아무것도 옮기거나 덮지 않고 거절해야 한다
        Map<String, String> m = new java.util.LinkedHashMap<>(original);
        m.put("path.0", other.toString());
        m.put("stored.0", "items/0/secret.txt");
        ConfFile.write(manifest, m);
        IOException e = assertThrows(IOException.class, () -> DataBackup.restore(b, List.of(data)));
        assertTrue(e.getMessage().contains("not in backup.paths"), e.getMessage());
        assertEquals("must stay", Files.readString(other));
        assertEquals("new db", Files.readString(data));
        assertFalse(Files.exists(b.resolve("rejected")), "nothing was moved aside");

        // 사본 위치를 백업 폴더 밖으로 돌린 매니페스트
        m = new java.util.LinkedHashMap<>(original);
        m.put("stored.0", "../../elsewhere/secret.txt");
        ConfFile.write(manifest, m);
        assertThrows(IOException.class, () -> DataBackup.restore(b, List.of(data)));

        // 짝 파일이 아닌 이름
        m = new java.util.LinkedHashMap<>(original);
        m.put("companions.0", "../../elsewhere/secret.txt");
        ConfFile.write(manifest, m);
        assertThrows(IOException.class, () -> DataBackup.restore(b, List.of(data)));
        assertEquals("new db", Files.readString(data));

        // 원래 매니페스트면 복원된다
        ConfFile.write(manifest, original);
        DataBackup.restore(b, List.of(data));
        assertEquals("good db", Files.readString(data));
    }

    @Test
    void anExistingBackupIsNotOverwrittenAndAFailureLeavesNoPartialCopy() throws Exception {
        Path f = write(tmp.resolve("data/x"), "x");
        Path root = tmp.resolve("backups");
        DataBackup.create(List.of(f), root, "job");
        assertThrows(IOException.class, () -> DataBackup.create(List.of(f), root, "job"));
        assertThrows(IOException.class, () -> DataBackup.restore(tmp.resolve("no-such-backup"), List.of(f)));
    }

    @Test
    void pruneKeepsTheNewestAndTheProtectedOnesAndDropsPartials() throws Exception {
        Path f = write(tmp.resolve("data/x"), "x");
        Path root = tmp.resolve("backups");
        Path a = DataBackup.create(List.of(f), root, "a");
        Thread.sleep(20);
        Path bb = DataBackup.create(List.of(f), root, "b");
        Thread.sleep(20);
        Path c = DataBackup.create(List.of(f), root, "c");
        Files.createDirectories(root.resolve("d.part"));

        List<String> removed = DataBackup.prune(root, 1, Set.of(a));
        assertTrue(removed.containsAll(List.of("b", "d.part")), removed.toString());
        assertTrue(Files.exists(a), "protected");
        assertFalse(Files.exists(bb));
        assertTrue(Files.exists(c), "newest");
    }

    @Test
    void requiredSpaceHasAMargin() {
        assertEquals(1100 + 100L * 1024 * 1024, DataBackup.required(1000));
    }
}
