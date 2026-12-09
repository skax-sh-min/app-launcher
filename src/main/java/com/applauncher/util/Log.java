package com.applauncher.util;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.stream.Stream;

/**
 * 런처 자신의 로그 — 날짜별 파일({@code launcher-yyyy-MM-dd.log}) + 표준 출력. 앱의 출력은 여기를 거치지 않는다(DESIGN §5.2).
 * 로깅 라이브러리를 쓰지 않는다(DESIGN §2.2).
 */
public final class Log {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX");

    private static volatile Log instance = new Log(null, System.out, ZoneId.systemDefault(), 30);

    private final Path dir;
    private final PrintStream console;
    private final ZoneId zone;
    private final int keepDays;
    private LocalDate openDate;
    private PrintStream file;

    private Log(Path dir, PrintStream console, ZoneId zone, int keepDays) {
        this.dir = dir;
        this.console = console;
        this.zone = zone;
        this.keepDays = keepDays;
    }

    /** 로그 폴더를 정한다. {@code dir} 이 null 이면 표준 출력만. */
    public static synchronized void configure(Path dir, PrintStream console, ZoneId zone, int keepDays) {
        instance.closeFile();
        instance = new Log(dir, console, zone, keepDays);
    }

    public static void info(String app, String message) {
        instance.write("INFO ", app, message);
    }

    public static void warn(String app, String message) {
        instance.write("WARN ", app, message);
    }

    public static void error(String app, String message) {
        instance.write("ERROR", app, message);
    }

    private synchronized void write(String level, String app, String message) {
        ZonedDateTime now = ZonedDateTime.now(zone);
        String line = TS.format(now) + " " + level + " [" + (app == null ? "launcher" : app) + "] " + message;
        if (console != null) console.println(line);
        if (dir == null) return;
        try {
            if (file == null || !now.toLocalDate().equals(openDate)) rotate(now.toLocalDate());
            file.println(line);
            file.flush();
        } catch (IOException e) {
            if (console != null) console.println("(log file unavailable: " + e.getMessage() + ")");
        }
    }

    private void rotate(LocalDate date) throws IOException {
        closeFile();
        Files.createDirectories(dir);
        Path p = dir.resolve("launcher-" + date + ".log");
        file = new PrintStream(Files.newOutputStream(p, StandardOpenOption.CREATE, StandardOpenOption.APPEND), true,
                StandardCharsets.UTF_8);
        openDate = date;
        prune(date);
    }

    private void prune(LocalDate today) {
        LocalDate cutoff = today.minusDays(keepDays);
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().matches("launcher-\\d{4}-\\d{2}-\\d{2}\\.log")).forEach(p -> {
                String d = p.getFileName().toString().substring(9, 19);
                if (LocalDate.parse(d).isBefore(cutoff)) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 다음에 다시
                    }
                }
            });
        } catch (IOException ignored) {
            // 정리는 부가 기능
        }
    }

    private void closeFile() {
        if (file != null) file.close();
        file = null;
    }
}
