package com.applauncher.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.applauncher.config.AppConfig;
import com.applauncher.config.AppConfigParser;
import com.applauncher.testkit.StubJars;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 버전 정보 캐시 — 파일이 그대로면 다시 읽지 않고, 바뀌면(사람이 고쳐도) 알아챈다. */
class AppLayoutTest {

    @TempDir
    Path tmp;

    private AppConfig cfg(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "app");
        m.put("home", tmp.resolve("home").toString().replace('\\', '/'));
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return AppConfigParser.parse(m, "app", tmp).config();
    }

    @Test
    void thePointerIsReReadOnlyWhenTheFileChanges() throws Exception {
        AppLayout layout = new AppLayout(cfg());
        assertEquals(Optional.empty(), layout.current());

        layout.setCurrent("1.0.0");
        assertEquals(Optional.of("1.0.0"), layout.current());
        layout.setCurrent("1.1.0");                      // 같은 크기 — 직접 바꾼 것은 바로 보인다
        assertEquals(Optional.of("1.1.0"), layout.current());

        // 사람이 고친 경우(같은 크기, 다른 시각)
        Path p = layout.pointer();
        Files.writeString(p, "1.2.0\n");
        Files.setLastModifiedTime(p, FileTime.from(Instant.now().plusSeconds(5)));
        assertEquals(Optional.of("1.2.0"), layout.current());

        Files.delete(p);
        assertEquals(Optional.empty(), layout.current());
        assertEquals("none", layout.runVersion());
    }

    @Test
    void aFixedJarIsOpenedAgainOnlyWhenItChanges() throws Exception {
        Path jar = tmp.resolve("home/bin/tool.jar");
        AppLayout layout = new AppLayout(cfg("jar.path", "bin/tool.jar"));
        assertEquals("unknown", layout.runVersion());

        StubJars.write(jar, "2.0.0");
        assertEquals("2.0.0", layout.runVersion());
        assertEquals("2.0.0", layout.runVersion());

        StubJars.write(jar, "2.1.0");
        Files.setLastModifiedTime(jar, FileTime.from(Instant.now().plusSeconds(5)));
        assertEquals("2.1.0", layout.runVersion());
    }
}
