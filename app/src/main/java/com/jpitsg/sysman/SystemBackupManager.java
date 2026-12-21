package com.jpitsg.sysman;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;

/**
 * Makes backups on the server, at the press of a button or every day at a set time, and sees to it
 * that only one backup or restore runs at a time.
 *
 * <p>An automatic backup starts when its alarm goes off. If the server can't be reached then, it
 * starts as soon as Remote Link has heard from the server again.
 */
final class SystemBackupManager {
    /** How long to wait after each automatic backup that failed. After the last one, the day is given up. */
    private static final long[] RETRY_MILLIS = {15 * 60_000L, 30 * 60_000L, 60 * 60_000L, 120 * 60_000L};
    private static final long WAKE_LIMIT_MILLIS = 20 * 60_000L;

    private static final int IDLE = 0;
    private static final int BACKING_UP = 1;
    private static final int RESTORING = 2;

    interface Done {
        /** On the main thread, with what went wrong or null. */
        void onDone(String failure);
    }

    private static int running = IDLE;
    /** What went wrong with the last automatic backup, or null. */
    private static String failure;
    private static int failures;
    /** The time of day that failed, as a moment. */
    private static long failedSlot;
    private static long retryAtMillis;

    private SystemBackupManager() {
    }

    static synchronized boolean isBusy() {
        return running != IDLE;
    }

    static synchronized boolean isRestoring() {
        return running == RESTORING;
    }

    /** Keeps backups away until {@link #endRestore}. False when a backup or restore is already running. */
    static boolean beginRestore(Context context) {
        return begin(context, RESTORING);
    }

    static void endRestore(Context context) {
        end(context);
    }

    /** Makes a backup now. False when a backup or restore is already running. */
    static boolean backUp(Context context, final Done done) {
        final Context app = context.getApplicationContext();
        if (!begin(app, BACKING_UP)) {
            return false;
        }
        LogStore.append(app, "backup", "Backup started");
        run(app, "Backup", done);
        return true;
    }

    /** Sets the alarm for the next automatic backup, or removes it when they are off. */
    static void sync(Context context, String reason) {
        Context app = context.getApplicationContext();
        if (Config.get(app).autoBackupEnabled()) {
            AlarmScheduler.scheduleAutomaticBackup(app, nextMillis(app), reason);
        } else {
            AlarmScheduler.cancelAutomaticBackup(app);
        }
    }

    /** The settings of automatic backups are new, so what happened under the old ones no longer matters. */
    static void settingsChanged(Context context, String reason) {
        forgetFailure();
        sync(context, reason);
    }

    static void handleAlarm(Context context) {
        Context app = context.getApplicationContext();
        // First, so that tomorrow's backup doesn't depend on how this one goes.
        sync(app, "after-alarm");
        if (!isWaiting(app)) {
            return;
        }
        if (!RemoteLinkService.isRunning() || !RemoteLinkStateStore.isConnected(app)) {
            LogStore.append(app, "backup", "Automatic backup is waiting for Remote Link");
            RemoteLinkManager.sync(app, "automatic-backup");
            return;
        }
        startIfDue(app);
    }

    /**
     * Starts the automatic backup if there is one to make. Called whenever the server is heard from,
     * which is what makes up for a backup that was missed.
     */
    static void startIfDue(Context context) {
        final Context app = context.getApplicationContext();
        synchronized (SystemBackupManager.class) {
            long now = System.currentTimeMillis();
            if (isBusy() || !SystemBackupStateStore.isServerAvailable(app) || !isDue(app)
                    || retryPending(now) || gaveUp(app, now) || !begin(app, BACKING_UP)) {
                return;
            }
        }
        LogStore.append(app, "backup", "Automatic backup started");
        run(app, "Automatic backup", new Done() {
            @Override
            public void onDone(String problem) {
                if (problem != null) {
                    remember(app, problem);
                    sync(app, "after-failure");
                    SystemBackupStateStore.notifyChanged(app);
                }
            }
        });
    }

    /** When the next automatic backup is planned: the next try if one is coming, or the time that was chosen. */
    static synchronized long nextMillis(Context context) {
        Config config = Config.get(context);
        long now = System.currentTimeMillis();
        long next = BackupSchedule.next(now, config.autoBackupHour(), config.autoBackupMinute());
        return retryPending(now) ? Math.min(next, retryAtMillis) : next;
    }

    /** Whether a backup is to be made as soon as the server is heard from. */
    static synchronized boolean isWaiting(Context context) {
        long now = System.currentTimeMillis();
        return isDue(context) && !retryPending(now) && !gaveUp(context, now);
    }

    static synchronized String lastFailure() {
        return failure;
    }

    private static boolean isDue(Context context) {
        Config config = Config.get(context);
        // The server is asked too: a backup can be there although its answer got lost on the way.
        return config.autoBackupEnabled() && BackupSchedule.due(System.currentTimeMillis(),
                config.autoBackupHour(), config.autoBackupMinute(), config.autoBackupSinceMillis(),
                config.lastBackupMillis(), SystemBackupStateStore.backupModifiedAtMillis(context));
    }

    private static boolean retryPending(long now) {
        // More than the longest wait ahead means that the clock was set back meanwhile.
        return now < retryAtMillis && retryAtMillis - now <= RETRY_MILLIS[RETRY_MILLIS.length - 1];
    }

    private static boolean gaveUp(Context context, long now) {
        return failures > RETRY_MILLIS.length && failedSlot == slot(context, now);
    }

    private static long slot(Context context, long now) {
        Config config = Config.get(context);
        return BackupSchedule.latest(now, config.autoBackupHour(), config.autoBackupMinute());
    }

    private static synchronized void remember(Context context, String problem) {
        long now = System.currentTimeMillis();
        long slot = slot(context, now);
        if (slot != failedSlot) {
            failedSlot = slot;
            failures = 0;
        }
        failure = problem;
        failures++;
        retryAtMillis = failures <= RETRY_MILLIS.length ? now + RETRY_MILLIS[failures - 1] : 0L;
    }

    private static synchronized void forgetFailure() {
        failure = null;
        failures = 0;
        failedSlot = 0L;
        retryAtMillis = 0L;
    }

    private static boolean begin(Context context, int operation) {
        synchronized (SystemBackupManager.class) {
            if (running != IDLE) {
                return false;
            }
            running = operation;
        }
        SystemBackupStateStore.notifyChanged(context);
        return true;
    }

    private static void end(Context context) {
        synchronized (SystemBackupManager.class) {
            running = IDLE;
        }
        SystemBackupStateStore.notifyChanged(context);
    }

    private static void run(final Context app, final String name, final Done done) {
        // Taken here and not on the thread: an alarm keeps the phone awake only until its receiver returns.
        final PowerManager.WakeLock wakeLock = stayAwake(app);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Throwable error = null;
                try {
                    upload(app);
                } catch (Exception | OutOfMemoryError e) {
                    // Without anyone looking, a crash would only be repeated at the next start.
                    error = e;
                } finally {
                    if (wakeLock != null && wakeLock.isHeld()) {
                        wakeLock.release();
                    }
                }
                final String problem = error == null
                        ? null : RemoteBackupClient.failureMessage(error, "Backup failed");
                LogStore.append(app, "backup", problem == null ? name + " completed" : name + " failed: " + problem);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        if (problem == null) {
                            // Any backup will do, so there is nothing left to try again.
                            forgetFailure();
                            sync(app, "after-backup");
                        }
                        end(app);
                        if (done != null) {
                            done.onDone(problem);
                        }
                    }
                });
            }
        }, "SystemManagerBackup").start();
    }

    private static void upload(Context app) throws Exception {
        Config config = Config.get(app);
        long previousMillis = config.lastBackupMillis();
        long backupMillis = System.currentTimeMillis();
        File archive;
        // The backup itself should say when it was made. The phone may only say so once it is stored.
        config.setLastBackupMillis(backupMillis);
        try {
            archive = SystemBackupArchive.create(app);
        } finally {
            config.setLastBackupMillis(previousMillis);
        }
        try {
            RemoteBackupClient.upload(app, archive);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            archive.delete();
        }
        config.setLastBackupMillis(backupMillis);
    }

    private static PowerManager.WakeLock stayAwake(Context app) {
        PowerManager power = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        if (power == null) {
            return null;
        }
        PowerManager.WakeLock wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SystemManager:backup");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(WAKE_LIMIT_MILLIS);
        return wakeLock;
    }
}
