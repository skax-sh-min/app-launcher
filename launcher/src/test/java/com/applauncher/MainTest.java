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
