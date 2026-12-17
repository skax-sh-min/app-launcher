package com.applauncher.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 비밀 파일의 권한과 설정 파일의 쓰기 권한 점검.
 *
 * <ul>
 *   <li>POSIX — {@code rw-------}.</li>
 *   <li>Windows — 파일은 보통 폴더의 ACL 을 물려받는다. {@code C:\} 바로 아래 만든 폴더처럼 일반 사용자가 읽고 쓸 수 있는 곳에 토큰을 두면 누구나
 *       관리 API 를 부를 수 있으므로, 소유자 · SYSTEM · Administrators 만 남긴 ACL 로 바꾼다. 관리자는 어차피 소유권을 가져갈 수 있고, 관리자 권한
 *       창의 {@code --ctl} 이 서비스 계정(예: LocalSystem)의 토큰을 읽을 수 있어야 하기 때문에 Administrators 를 남긴다.</li>
 * </ul>
 */
public final class FilePermissions {

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final Set<AclEntryPermission> WRITES = EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
            AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER, AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD);
    private static final Optional<String> SELF = ProcessHandle.current().info().user();

    private FilePermissions() {
    }

    /** 소유자만(Windows 는 소유자 · SYSTEM · Administrators) 읽고 쓸 수 있게 한다. 둘 다 지원하지 않는 파일 시스템이면 그대로 둔다. */
    public static void restrictToOwner(Path p) throws IOException {
        Set<String> views = p.getFileSystem().supportedFileAttributeViews();
        if (views.contains("posix")) {
            Files.setPosixFilePermissions(p, OWNER_ONLY);
            return;
        }
        AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (view == null) return;
        List<AclEntry> acl = new ArrayList<>();
        for (UserPrincipal who : trusted(p)) {
            acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(who)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
        }
        view.setAcl(acl);
    }

    /**
     * 소유자(Windows 는 SYSTEM · Administrators 와 이 프로세스의 계정도) 말고 누가 이 파일이나 폴더를 바꿀 수 있는가 — 경고용. POSIX 는
     * {@code group}/{@code others}, Windows 는 그 계정 이름. 알 수 없으면 빈 목록.
     *
     * <p>이 프로세스의 계정을 빼는 까닭: 런처에게 그것은 서비스 계정이다. 관리자 권한으로 만든 폴더는 소유자가 {@code Administrators} 이고 서비스
     * 계정은 따로 허용된다(docs/INSTALLATION.md 의 {@code icacls}). 그 계정까지 경고하면 권장 설정에서도 경고가 사라지지 않는다.
     */
    public static List<String> othersWhoCanWrite(Path p) {
        try {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return List.of();
            if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS);
                List<String> out = new ArrayList<>();
                if (perms.contains(PosixFilePermission.GROUP_WRITE)) out.add("group");
                if (perms.contains(PosixFilePermission.OTHERS_WRITE)) out.add("others");
                return out;
            }
            AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) return List.of();
            Set<UserPrincipal> trusted = trusted(p);
            self(p).ifPresent(trusted::add);
            Set<String> out = new LinkedHashSet<>();
            for (AclEntry e : view.getAcl()) {
                if (e.type() != AclEntryType.ALLOW || e.flags().contains(AclEntryFlag.INHERIT_ONLY)) continue;
                if (trusted.contains(e.principal()) || e.principal().getName().endsWith("\\TrustedInstaller")) continue;
                if (e.permissions().stream().anyMatch(WRITES::contains)) out.add(e.principal().getName());
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** 소유자와, 찾을 수 있으면 SYSTEM · Administrators. 이름을 못 찾는 Windows(내장 계정 이름이 번역된 경우 등)에서는 소유자만. */
    private static Set<UserPrincipal> trusted(Path p) throws IOException {
        Set<UserPrincipal> out = new LinkedHashSet<>();
        out.add(Files.getOwner(p, LinkOption.NOFOLLOW_LINKS));
        UserPrincipalLookupService lookup = p.getFileSystem().getUserPrincipalLookupService();
        for (String name : List.of("NT AUTHORITY\\SYSTEM", "BUILTIN\\Administrators")) {
            try {
                out.add(lookup.lookupPrincipalByName(name));
            } catch (IOException | UnsupportedOperationException ignored) {
                // 이 이름이 없는 시스템 — 소유자만으로도 막는 목적은 이룬다
            }
        }
        return out;
    }

    /**
     * 이 프로세스가 도는 계정({@code DOMAIN\name}). 못 찾으면 없음. 경고에만 쓴다 — {@link #restrictToOwner} 에 넣으면 관리자 창의 {@code --ctl}
     * 이 LocalSystem 서비스의 토큰을 읽을 때 그 관리자 계정이 토큰 ACL 에 더해진다.
     */
    private static Optional<UserPrincipal> self(Path p) {
        if (SELF.isEmpty()) return Optional.empty();
        try {
            return Optional.of(p.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(SELF.get()));
        } catch (IOException | UnsupportedOperationException e) {
            return Optional.empty();
        }
    }
}
