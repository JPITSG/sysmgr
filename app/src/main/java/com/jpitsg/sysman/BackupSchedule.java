package com.jpitsg.sysman;

import java.util.Calendar;

/**
 * When the daily automatic backup is due, in the phone's own time zone. Only looks at the clock and
 * the numbers it is given.
 */
final class BackupSchedule {
    private BackupSchedule() {
    }

    /** The first time after {@code now} that the clock shows this hour and minute. */
    static long next(long now, int hour, int minute) {
        long today = at(now, 0, hour, minute);
        return today > now ? today : at(now, 1, hour, minute);
    }

    /** The last time up to {@code now} that the clock showed this hour and minute. */
    static long latest(long now, int hour, int minute) {
        long today = at(now, 0, hour, minute);
        return today <= now ? today : at(now, -1, hour, minute);
    }

    /**
     * Whether the backup that the last such time called for is still to be made. A phone that was
     * off or offline then owes it until there is a backup from after that time, whoever made it.
     *
     * @param since when this schedule was chosen; it owes nothing for times before that
     * @param backups when backups were made, as far as anyone can say; 0 says nothing
     */
    static boolean due(long now, int hour, int minute, long since, long... backups) {
        long slot = latest(now, hour, minute);
        boolean due = slot > known(since, now);
        for (long backup : backups) {
            due &= slot > known(backup, now);
        }
        return due;
    }

    /** A time that is still to come was read off a wrong clock. Believing it would hold up every backup until then. */
    private static long known(long time, long now) {
        return time > now ? 0L : time;
    }

    private static long at(long now, int days, int hour, int minute) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(now);
        // The day first: where the clocks change, this hour can be missing on the day it is now.
        calendar.add(Calendar.DAY_OF_YEAR, days);
        calendar.set(Calendar.HOUR_OF_DAY, hour);
        calendar.set(Calendar.MINUTE, minute);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTimeInMillis();
    }
}
