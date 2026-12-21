package com.jpitsg.sysman;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Random;
import java.util.TimeZone;

/** When automatic backups are due, in several time zones and across the days on which clocks change. */
final class BackupScheduleTests {
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static int checks;

    private BackupScheduleTests() {
    }

    public static void main(String[] args) {
        for (String zone : new String[]{"UTC", "Europe/Vienna", "America/New_York", "Asia/Singapore",
                "Australia/Lord_Howe", "America/St_Johns"}) {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            nextAndLatest();
            due();
            aYear();
            random();
        }
        clockChange();
        travel();
        System.out.println("BackupScheduleTests OK, " + checks + " checks");
    }

    private static void nextAndLatest() {
        long noon = at(2026, 12, 21, 12, 0);
        equal(at(2026, 12, 22, 3, 0), BackupSchedule.next(noon, 3, 0), "next is tomorrow");
        equal(at(2026, 12, 21, 23, 30), BackupSchedule.next(noon, 23, 30), "next is today");
        equal(at(2026, 12, 21, 3, 0), BackupSchedule.latest(noon, 3, 0), "latest is today");
        equal(at(2026, 12, 20, 23, 30), BackupSchedule.latest(noon, 23, 30), "latest is yesterday");
        // At the very moment, which is when the alarm goes off, it is today's turn and the next is tomorrow.
        equal(noon, BackupSchedule.latest(noon, 12, 0), "latest is now");
        equal(at(2026, 12, 22, 12, 0), BackupSchedule.next(noon, 12, 0), "next is a day from now");
        equal(at(2027, 1, 1, 0, 0), BackupSchedule.next(at(2026, 12, 31, 23, 59), 0, 0), "next is next year");
    }

    private static void due() {
        long three = at(2026, 12, 21, 3, 0);
        long longAgo = at(2026, 12, 1, 12, 0);
        long yesterday = three - 24 * HOUR + MINUTE;
        check(BackupSchedule.due(three, 3, 0, longAgo, yesterday, 0L), "due on time");
        check(BackupSchedule.due(three + 20 * HOUR, 3, 0, longAgo, yesterday), "due later when it was missed");
        check(BackupSchedule.due(three, 3, 0, longAgo, 0L, 0L), "due when there never was a backup");
        check(!BackupSchedule.due(three - 1, 3, 0, longAgo, yesterday), "not due too early");
        check(!BackupSchedule.due(three + HOUR, 3, 0, longAgo, three + MINUTE, 0L), "not due once it is made");
        check(!BackupSchedule.due(three + HOUR, 3, 0, longAgo, yesterday, three + MINUTE),
                "not due when only the server knows of it");
        check(!BackupSchedule.due(three + HOUR, 3, 0, three + MINUTE, yesterday), "nothing missed before it was on");
        check(BackupSchedule.due(three + 24 * HOUR, 3, 0, three + MINUTE, yesterday), "due the day after");

        // Times from a clock that ran ahead must neither hold up backups nor hide one that was made.
        long wrong = at(2031, 1, 1, 0, 0);
        check(BackupSchedule.due(three, 3, 0, wrong, yesterday), "a wrong start does not hold it up");
        check(BackupSchedule.due(three, 3, 0, longAgo, wrong), "a wrong backup date does not hold it up");
        check(!BackupSchedule.due(three + 3 * MINUTE, 3, 0, longAgo, three, three + 5 * MINUTE),
                "a server a little ahead does not make it due again");
    }

    /** Looks at the clock every few minutes for a year and makes a backup when one is due. */
    private static void aYear() {
        for (int[] time : new int[][]{{3, 0}, {2, 30}, {1, 30}, {0, 0}, {23, 59}}) {
            long now = at(2026, 1, 1, 12, 0);
            long end = at(2027, 1, 1, 12, 0);
            long since = now;
            long last = 0L;
            int made = 0;
            while (now < end) {
                if (BackupSchedule.due(now, time[0], time[1], since, last)) {
                    LocalDateTime local = local(now);
                    LocalDateTime asked = local.toLocalDate().atTime(time[0], time[1]);
                    if (asked.isAfter(local)) {
                        asked = asked.minusDays(1);
                    }
                    check(local.isBefore(asked.plusMinutes(65)),
                            "made in time: " + local + " for " + asked);
                    last = now;
                    made++;
                }
                now += 5 * MINUTE;
            }
            equal(365, made, "one a day for " + time[0] + ":" + time[1]);
        }
    }

    private static void random() {
        Random random = new Random(20261221);
        for (int i = 0; i < 20_000; i++) {
            long now = at(2026, 1, 1, 0, 0) + (long) (random.nextDouble() * 3 * 365 * 24 * HOUR);
            int hour = random.nextInt(24);
            int minute = random.nextInt(60);
            long next = BackupSchedule.next(now, hour, minute);
            long latest = BackupSchedule.latest(now, hour, minute);
            check(next > now && latest <= now, "on either side of now");
            check(next - latest >= 22 * HOUR && next - latest <= 26 * HOUR, "a day apart");
            check(shows(next, hour, minute) && shows(latest, hour, minute), "at the chosen time");
            check(BackupSchedule.latest(next, hour, minute) == next, "the next one becomes the latest");
        }
    }

    /** True when the clock shows this time, or when it skipped it that day. */
    private static boolean shows(long moment, int hour, int minute) {
        LocalDateTime local = local(moment);
        LocalTime time = LocalTime.of(hour, minute);
        LocalDate day = local.toLocalDate();
        ZoneId zone = ZoneId.systemDefault();
        return local.toLocalTime().equals(time) || !day.atTime(time).atZone(zone).toLocalTime().equals(time);
    }

    /** The night the clocks go forward skips 02:30; the night before must not look for 03:30 because of it. */
    private static void clockChange() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Vienna"));
        long made = at(2026, 3, 28, 2, 31);
        long before = at(2026, 3, 29, 1, 0);
        equal(at(2026, 3, 28, 2, 30), BackupSchedule.latest(before, 2, 30), "the night before is unchanged");
        check(!BackupSchedule.due(before, 2, 30, 0L, made), "not due before the clocks change");
        check(BackupSchedule.due(at(2026, 3, 29, 4, 0), 2, 30, 0L, made), "due after they changed");
    }

    /** The phone moves to another time zone between two backups: at most one extra backup, and none is left out. */
    private static void travel() {
        for (String to : new String[]{"Europe/London", "America/Los_Angeles", "Europe/Helsinki", "Asia/Singapore"}) {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Vienna"));
            long last = at(2026, 6, 10, 3, 1);
            long now = at(2026, 6, 10, 14, 0);
            long end = now + 7 * 24 * HOUR;
            TimeZone.setDefault(TimeZone.getTimeZone(to));
            int made = 0;
            for (; now < end; now += 5 * MINUTE) {
                if (BackupSchedule.due(now, 3, 0, 0L, last)) {
                    check(now - last <= 32 * HOUR, "no day left out on the way to " + to);
                    last = now;
                    made++;
                }
            }
            check(made == 7 || made == 8, "one a day after moving to " + to + ", got " + made);
        }
    }

    private static long at(int year, int month, int day, int hour, int minute) {
        return LocalDateTime.of(year, month, day, hour, minute).atZone(ZoneId.systemDefault())
                .toInstant().toEpochMilli();
    }

    private static LocalDateTime local(long moment) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(moment), ZoneId.systemDefault());
    }

    private static void equal(long expected, long actual, String what) {
        check(expected == actual, what + ": expected " + expected + ", got " + actual);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            throw new AssertionError(TimeZone.getDefault().getID() + ": " + what);
        }
    }
}
