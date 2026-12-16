package com.applauncher.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.applauncher.config.AppConfigParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 등록 요청을 설정 파일 값으로 옮기는 규칙(DESIGN §9.6). */
class RegistrarTest {

    @Test
    void argumentsAreWrittenSoTheyReadBackTheSame() throws Exception {
        List<String> opts = List.of("-Xmx1g", "-Dname=a b", "", "-Dp=C:/x y/z");
        String joined = Registrar.joinArgs("javaOpts", opts);
        assertEquals("-Xmx1g \"-Dname=a b\" \"\" \"-Dp=C:/x y/z\"", joined);
        assertEquals(opts, AppConfigParser.split(joined));
        assertThrows(Exception.class, () -> Registrar.joinArgs("args", List.of("say \"hi\"")));
        assertThrows(Exception.class, () -> Registrar.joinArgs("args", List.of("--x=${env.HOME}")), "the setting file would substitute it");
        assertThrows(Exception.class, () -> Registrar.joinArgs("args", List.of("--note", "a #b")), "read back as a comment");
    }

    @Test
    void theJarNameKeepsItsShapeWithTheVersionReplaced() {
        assertEquals("md2docu-{version}.jar", Registrar.versionedName("md2docu-1.2.3.jar", "1.2.3", "md2docu"));
        assertEquals("app-{version}-boot.jar", Registrar.versionedName("app-0.5-boot.jar", "0.5", "app"));
        assertEquals("tool-{version}.jar", Registrar.versionedName("tool.jar", "2.0.0", "tool"), "no version in the name");
    }
}
