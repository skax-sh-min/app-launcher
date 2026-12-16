package com.applauncher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path home;

    @Test
    void validateOptionAndLegacyCommandProduceSameResult() throws Exception {
        assertValidationMatches(0, "launcher.properties: ok");

        Files.writeString(home.resolve("launcher.properties"), "api.port=invalid\n");
        assertValidationMatches(1, "api.port must be 0-65535");
    }

    @Test
    void prefixedCommandsDispatchLikeLegacyCommands() throws Exception {
        Files.writeString(home.resolve("launcher.properties"), "api.port=invalid\n");
        assertCommandMatches("--run", "run", 1, "configuration error");
        assertCommandMatches("--add-app", "add-app", 1, "add-app failed");
        assertCommandMatches("--ctl", "ctl", 2, "--ctl needs a command");
    }

    @Test
    void versionShortOptionMatchesLongOption() {
        ByteArrayOutputStream longOutput = new ByteArrayOutputStream();
        ByteArrayOutputStream shortOutput = new ByteArrayOutputStream();
        assertEquals(0, Main.run(new String[] {"--version"}, new PrintStream(longOutput, true, StandardCharsets.UTF_8)));
        assertEquals(0, Main.run(new String[] {"-v"}, new PrintStream(shortOutput, true, StandardCharsets.UTF_8)));
        assertEquals(longOutput.toString(StandardCharsets.UTF_8), shortOutput.toString(StandardCharsets.UTF_8));
    }

    @Test
    void homeWithoutAFolderIsAUsageErrorForEveryCommand() {
        String[][] cases = {
                {"--run", "--home"}, {"--validate", "--home"}, {"--ctl", "status", "--home"},
                {"--install", "--home"}, {"--add-app", "--home"}, {"--run", "--home", "--validate"}, {"run", "--home"}};
        for (String[] args : cases) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int exit = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8));
            String text = out.toString(StandardCharsets.UTF_8);
            assertEquals(2, exit, String.join(" ", args) + " -> " + text);
            assertTrue(text.contains("--home needs a folder"), String.join(" ", args) + " -> " + text);
        }
    }

    @Test
    void cliMessagesAreAsciiSoAWindowsConsoleShowsThem() {
        // cp949 같은 콘솔 코드 페이지에 없는 문자(— 등)는 ? 로 찍힌다
        for (String[] args : new String[][] {{"--ctl", "--home", home.toString(), "status"}, {"--help"}, {"--ctl", "--home", home.toString(), "bogus"}}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8));
            String text = out.toString(StandardCharsets.UTF_8).replace(home.toString(), "HOME");
            assertTrue(text.chars().allMatch(c -> c < 128), String.join(" ", args) + " -> " + text);
        }
    }

    @Test
    void localApiUrlBracketsIpv6AndMapsWildcardsToLoopback() throws Exception {
        assertEquals("http://127.0.0.1:7070", settingsWithBind("127.0.0.1").localApiUrl(7070));
        assertEquals("http://127.0.0.1:7070", settingsWithBind("0.0.0.0").localApiUrl(7070));
        assertEquals("http://127.0.0.1:7070", settingsWithBind("::").localApiUrl(7070));
        assertEquals("http://[::1]:7070", settingsWithBind("::1").localApiUrl(7070));
        assertEquals("http://[::1]:7070", settingsWithBind("[::1]").localApiUrl(7070));
        assertEquals("http://localhost:7070", settingsWithBind("localhost").localApiUrl(7070));
    }

    @Test
    void ctlReachesForAnIpv6BindInsteadOfFailingOnTheUrl() throws Exception {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();   // 닫힌 포트 — 연결은 실패해야 하고, URL 오류가 나면 안 된다
        }
        Files.writeString(home.resolve("launcher.properties"), "api.bind=::1\napi.port=" + port + "\n");
        Files.writeString(home.resolve("launcher.token"), "t".repeat(32));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int exit = Main.run(new String[] {"--ctl", "--home", home.toString(), "status"}, new PrintStream(out, true, StandardCharsets.UTF_8));
        String text = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(text.contains("cannot reach the launcher API"), text);
    }

    private com.applauncher.config.LauncherSettings settingsWithBind(String bind) throws Exception {
        Files.writeString(home.resolve("launcher.properties"), "api.bind=" + bind + "\n");
        return com.applauncher.config.LauncherSettings.load(home);
    }

    private void assertCommandMatches(String option, String legacy, int expectedExitCode, String expectedOutput) {
        ByteArrayOutputStream optionOutput = new ByteArrayOutputStream();
        ByteArrayOutputStream legacyOutput = new ByteArrayOutputStream();
        int optionExit = Main.run(new String[] {option, "--home", home.toString()},
                new PrintStream(optionOutput, true, StandardCharsets.UTF_8));
        int legacyExit = Main.run(new String[] {legacy, "--home", home.toString()},
                new PrintStream(legacyOutput, true, StandardCharsets.UTF_8));

        assertEquals(expectedExitCode, optionExit);
        assertEquals(optionExit, legacyExit);
        assertEquals(optionOutput.toString(StandardCharsets.UTF_8), legacyOutput.toString(StandardCharsets.UTF_8));
        assertTrue(optionOutput.toString(StandardCharsets.UTF_8).contains(expectedOutput));
    }

    private void assertValidationMatches(int expectedExitCode, String expectedOutput) {
        ByteArrayOutputStream optionOutput = new ByteArrayOutputStream();
        ByteArrayOutputStream legacyOutput = new ByteArrayOutputStream();
        int optionExit = Main.run(new String[] {"--validate", "--home", home.toString()},
                new PrintStream(optionOutput, true, StandardCharsets.UTF_8));
        int legacyExit = Main.run(new String[] {"validate", "--home", home.toString()},
                new PrintStream(legacyOutput, true, StandardCharsets.UTF_8));

        assertEquals(expectedExitCode, optionExit);
        assertEquals(optionExit, legacyExit);
        assertEquals(optionOutput.toString(StandardCharsets.UTF_8), legacyOutput.toString(StandardCharsets.UTF_8));
        assertTrue(optionOutput.toString(StandardCharsets.UTF_8).contains(expectedOutput));
    }
}
