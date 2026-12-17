package com.applauncher.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.applauncher.config.LauncherSettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 토큰 파일은 소유자만, 설정을 남이 바꿀 수 있으면 경고 — 보안 개선 1. */
class FilePermissionsTest {

    @TempDir
    Path tmp;

    private static boolean posix(Path p) {
        return p.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /** 일반 사용자 그룹 — Windows 에서 이 이름을 못 찾으면 그 시험은 건너뛴다. */
    private static UserPrincipal users(Path p) {
        try {
            return p.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("BUILTIN\\Users");
        } catch (Exception e) {
            return null;
        }
    }

    /** {@code who} 에게 {@code perms} 를 더한다(폴더면 안쪽으로 물려준다). */
    private static void grant(Path p, UserPrincipal who, Set<AclEntryPermission> perms) throws Exception {
        AclFileAttributeView v = Files.getFileAttributeView(p, AclFileAttributeView.class);
        List<AclEntry> acl = new ArrayList<>(v.getAcl());
        AclEntry.Builder b = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(who).setPermissions(perms);
        if (Files.isDirectory(p)) b.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        acl.add(b.build());
        v.setAcl(acl);
    }

    @Test
    void writersOtherThanTheOwnerAreReportedAndRestrictRemovesThem() throws Exception {
        Path f = Files.writeString(tmp.resolve("app.properties"), "id=x\n");
        if (posix(f)) {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-rw-rw-"));
            assertEquals(List.of("group", "others"), FilePermissions.othersWhoCanWrite(f));
        } else {
            UserPrincipal users = users(f);
            assumeTrue(users != null, "no BUILTIN\\Users on this system");
            grant(f, users, EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.READ_DATA));
            assertTrue(FilePermissions.othersWhoCanWrite(f).contains(users.getName()), FilePermissions.othersWhoCanWrite(f).toString());
        }
        FilePermissions.restrictToOwner(f);
        assertEquals(List.of(), FilePermissions.othersWhoCanWrite(f));
        assertEquals("id=x\n", Files.readString(f), "the owner can still read it");
    }

    @Test
    void aNewTokenDoesNotInheritAParentFolderThatOthersCanRead() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("home"));
        UserPrincipal users = null;
        if (!posix(dir)) {
            users = users(dir);
            assumeTrue(users != null, "no BUILTIN\\Users on this system");
            grant(dir, users, EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES));
        }
        String token = Tokens.readOrCreate(dir.resolve("launcher.token"));
        Path file = dir.resolve("launcher.token");
        assertEquals(token, Files.readString(file).strip());
        assertFalse(Files.exists(dir.resolve("launcher.token.tmp")));
        if (posix(file)) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        } else {
            UserPrincipal u = users;
            List<AclEntry> acl = Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl();
            assertTrue(acl.stream().noneMatch(e -> e.principal().equals(u)), "the folder's Users entry must not reach the token: " + acl);
            assertTrue(acl.stream().anyMatch(e -> {
                try {
                    return e.principal().equals(Files.getOwner(file));
                } catch (Exception ex) {
                    return false;
                }
            }), acl.toString());
        }
    }

    @Test
    void anExistingTokenWrittenByAnOlderVersionIsNarrowedWhenRead() throws Exception {
        Path file = Files.writeString(tmp.resolve("app.token"), "a".repeat(64) + "\n");
        if (posix(file)) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"));
        } else {
            UserPrincipal users = users(file);
            assumeTrue(users != null, "no BUILTIN\\Users on this system");
            grant(file, users, EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.READ_DATA));
        }
        assertEquals("a".repeat(64), Tokens.readOrCreate(file));
        assertEquals(List.of(), FilePermissions.othersWhoCanWrite(file));
    }

    /** 관리자 권한으로 만든 폴더(소유자 Administrators)에 서비스 계정을 따로 허용한 경우 — docs/INSTALLATION.md 의 icacls. */
    @Test
    void theAccountTheLauncherRunsAsIsNotReportedWhenAdministratorsOwnTheFile() throws Exception {
        Path f = Files.writeString(tmp.resolve("app.properties"), "id=x\n");
        assumeTrue(!posix(f), "Windows ACLs only");
        UserPrincipalLookupService lookup = f.getFileSystem().getUserPrincipalLookupService();
        UserPrincipal self = lookup.lookupPrincipalByName(ProcessHandle.current().info().user().orElseThrow());
        grant(f, self, EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.READ_DATA));
        try {
            Files.setOwner(f, lookup.lookupPrincipalByGroupName("BUILTIN\\Administrators"));
        } catch (Exception e) {
            assumeTrue(false, "only an elevated process can hand the file to Administrators: " + e);
        }
        assertEquals(List.of(), FilePermissions.othersWhoCanWrite(f));
    }

    @Test
    void permissionWarningsNameTheAppsFolderOnce() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("lh"));
        Path apps = Files.createDirectories(home.resolve("apps"));
        Files.writeString(apps.resolve("a.properties"), "id=a\n");
        Files.writeString(apps.resolve("b.properties"), "id=b\n");
        assertEquals(List.of(), LauncherSettings.load(home).permissionWarnings(), "a private temp folder is fine");
        if (posix(apps)) {
            Files.setPosixFilePermissions(apps, PosixFilePermissions.fromString("rwxrwxrwx"));
        } else {
            UserPrincipal users = users(apps);
            assumeTrue(users != null, "no BUILTIN\\Users on this system");
            grant(apps, users, EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.ADD_FILE, AclEntryPermission.READ_DATA));
        }
        List<String> w = LauncherSettings.load(home).permissionWarnings();
        assertEquals(1, w.stream().filter(s -> s.startsWith(apps.toString() + " ")).count(), w.toString());
    }
}
