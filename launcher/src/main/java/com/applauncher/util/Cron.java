package com.applauncher.util;

import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;

/**
 * 다섯 필드 cron 식 — {@code 분 시 일 월 요일}. 지원하는 문법은 {@code *}, 숫자, {@code a-b}, {@code a,b}, {@code *}/{@code n},
 * {@code a-b/n} 뿐이다(DESIGN §2.3). 초 필드와 {@code L} {@code W} {@code #} {@code ?} 는 거절한다.
 *
 * <p>요일은 0~7(0 과 7 이 일요일). 일과 요일이 둘 다 {@code *} 가 아니면 <b>둘 중 하나</b>만 맞아도 된다(전통 cron 규칙).
 */
public final class Cron {

    private final BitSet minutes;
    private final BitSet hours;
    private final BitSet days;
    private final BitSet months;
    private final BitSet weekdays;
    private final boolean dayAny;
    private final boolean weekdayAny;
    private final String text;

    private Cron(String text, BitSet minutes, BitSet hours, BitSet days, BitSet months, BitSet weekdays,
                 boolean dayAny, boolean weekdayAny) {
        this.text = text;
        this.minutes = minutes;
        this.hours = hours;
        this.days = days;
        this.months = months;
        this.weekdays = weekdays;
        this.dayAny = dayAny;
        this.weekdayAny = weekdayAny;
    }

    public static Cron parse(String expr) {
        if (expr == null) throw new IllegalArgumentException("cron expression is missing");
        String[] f = expr.strip().split("\\s+");
        if (f.length != 5) {
            throw new IllegalArgumentException("cron needs 5 fields (minute hour day month weekday): '" + expr + "'");
        }
        BitSet wd = field(f[4], 0, 7, "weekday");
        if (wd.get(7)) {
            wd.set(0);
            wd.clear(7);
        }
        return new Cron(expr.strip(), field(f[0], 0, 59, "minute"), field(f[1], 0, 23, "hour"), field(f[2], 1, 31, "day"),
                field(f[3], 1, 12, "month"), wd, f[2].equals("*"), f[4].equals("*"));
    }

    private static BitSet field(String spec, int min, int max, String name) {
        BitSet bits = new BitSet(max + 1);
        for (String part : spec.split(",", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("empty " + name + " entry in '" + spec + "'");
            int step = 1;
            String range = part;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                step = number(part.substring(slash + 1), 1, max, name);
                range = part.substring(0, slash);
            }
            int lo;
            int hi;
            if (range.equals("*")) {
                lo = min;
                hi = max;
            } else if (range.contains("-")) {
                String[] ab = range.split("-", -1);
                if (ab.length != 2) throw new IllegalArgumentException("bad " + name + " range '" + range + "'");
                lo = number(ab[0], min, max, name);
                hi = number(ab[1], min, max, name);
                if (lo > hi) throw new IllegalArgumentException("bad " + name + " range '" + range + "'");
            } else {
                lo = number(range, min, max, name);
                hi = slash >= 0 ? max : lo;
            }
            for (int i = lo; i <= hi; i += step) bits.set(i);
        }
        return bits;
    }

    private static int number(String s, int min, int max, String name) {
        if (!s.matches("\\d{1,2}")) throw new IllegalArgumentException("bad " + name + " value '" + s + "'");
        int v = Integer.parseInt(s);
        if (v < min || v > max) throw new IllegalArgumentException(name + " " + v + " is outside " + min + "-" + max);
        return v;
    }

    /** {@code after} 보다 엄격히 뒤인 첫 시각(분 단위). 4년 안에 없으면 예외(예: 2월 30일). */
    public ZonedDateTime next(ZonedDateTime after) {
        ZonedDateTime t = after.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        ZonedDateTime limit = after.plusYears(4);
        while (t.isBefore(limit)) {
            if (!months.get(t.getMonthValue())) {
                t = t.withDayOfMonth(1).withHour(0).withMinute(0).plusMonths(1);
                continue;
            }
            if (!dayMatches(t)) {
                t = t.withHour(0).withMinute(0).plusDays(1);
                continue;
            }
            if (!hours.get(t.getHour())) {
                t = t.withMinute(0).plusHours(1);
                continue;
            }
            if (!minutes.get(t.getMinute())) {
                t = t.plusMinutes(1);
                continue;
            }
            return t;
        }
        throw new IllegalStateException("cron '" + text + "' never fires");
    }

    private boolean dayMatches(ZonedDateTime t) {
        boolean dom = days.get(t.getDayOfMonth());
        boolean dow = weekdays.get(t.getDayOfWeek().getValue() % 7);
        if (dayAny && weekdayAny) return true;
        if (dayAny) return dow;
        if (weekdayAny) return dom;
        return dom || dow;
    }

    @Override
    public String toString() {
        return text;
    }
}
