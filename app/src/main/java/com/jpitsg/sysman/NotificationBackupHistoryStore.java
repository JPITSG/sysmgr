package com.jpitsg.sysman;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The phone's own copy of every notification Notification Backup has queued for the
 * server, newest first, shown as the History on the Notification Backup page. Each
 * entry carries the details the backup record leaves out (see
 * {@link NotificationDetails}) and where it is on its way to the server: queued,
 * sent (the server acknowledged it) or not sent (the outbox was full and dropped it).
 *
 * <p>Every change runs on one background thread, in the order it was asked for: the
 * notification listener and the Remote Link never wait on this file, and an
 * acknowledgement can never be applied before the entry it is for.
 */
final class NotificationBackupHistoryStore {
    static final String ACTION_CHANGED = "com.jpitsg.sysman.action.NOTIFICATION_BACKUP_HISTORY_CHANGED";
    static final String STATE_QUEUED = "queued";
    static final String STATE_SENT = "sent";
    static final String STATE_DROPPED = "dropped";
    /** Served to Share by {@link NotificationImageProvider}, which tells them apart by this prefix. */
    static final String IMAGE_PREFIX = "notification-backup-";
    static final String IMAGE_DIR = "notification-backup-images";
    static final int MAX_ENTRIES = 1000;
    /** Only the newest pictures are kept; older entries keep their text. */
    static final int MAX_PICTURES = 100;
    private static final String HISTORY_FILE = "notification-backup-history.json";
    private static final String HISTORY_TMP_FILE = "notification-backup-history.json.tmp";
    private static final int JPEG_QUALITY = 85;
    private static final long PICTURE_TIMEOUT_MS = 4000L;
    private static final int EARLY_ACK_MEMORY = 256;
    private static final Object LOCK = new Object();

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(daemon("BackupHistory"));
    /** Pictures can come from another app's provider; a stuck one must not hold up the writer. */
    private static final ExecutorService PICTURE_LOADER = Executors.newCachedThreadPool(daemon("BackupHistoryPicture"));

    /** Acknowledged keys waiting to be written, applied together. Guarded by itself. */
    private static final Set<String> PENDING_SENT = new LinkedHashSet<>();
    private static boolean sentFlushQueued;
    /** Acknowledgements that reached the writer before their entry did. Writer thread only. */
    private static final LinkedHashSet<String> EARLY_ACKS = new LinkedHashSet<>();

    private NotificationBackupHistoryStore() {
    }

    static final class Entry {
        final String id;
        final String key;
        final long timestampMillis;
        final String packageName;
        final String source;
        final String subText;
        final String title;
        final String text;
        final String bigTitle;
        final String body;
        final String imageFileName;
        final String state;

        Entry(String id, String key, long timestampMillis, String packageName, String source, String subText,
              String title, String text, String bigTitle, String body, String imageFileName, String state) {
            this.id = safe(id);
            this.key = safe(key);
            this.timestampMillis = timestampMillis;
            this.packageName = safe(packageName);
            this.source = safe(source).isEmpty() ? "Notification" : source;
            this.subText = safe(subText);
            this.title = safe(title);
            this.text = safe(text);
            this.bigTitle = safe(bigTitle);
            this.body = safe(body);
            this.imageFileName = cleanImageFileName(imageFileName);
            this.state = STATE_SENT.equals(state) || STATE_DROPPED.equals(state) ? state : STATE_QUEUED;
        }

        boolean queued() {
            return STATE_QUEUED.equals(state);
        }

        boolean dropped() {
            return STATE_DROPPED.equals(state);
        }

        Entry withState(String newState) {
            return new Entry(id, key, timestampMillis, packageName, source, subText, title, text, bigTitle, body,
                    imageFileName, newState);
        }

        Entry withoutImage() {
            return new Entry(id, key, timestampMillis, packageName, source, subText, title, text, bigTitle, body,
                    "", state);
        }
    }

    /**
     * Records a notification that has just been queued for the server. Returns at once:
     * the picture is read and the entry written on the history's own thread.
     */
    static void recordQueued(Context context, JSONObject record, final NotificationDetails details) {
        final String key = NotificationBackup.keyOf(record);
        if (key.isEmpty() || details == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        final long shownAt = record.optLong("shown_at", System.currentTimeMillis());
        final String packageName = record.optString("package", "");
        final String label = record.optString("app_label", "");
        onWriter(app, new Runnable() {
            @Override
            public void run() {
                String picture = savePicture(app, details.picture, shownAt);
                String state = EARLY_ACKS.remove(key) ? STATE_SENT : STATE_QUEUED;
                Entry entry = new Entry(UUID.randomUUID().toString(), key, shownAt, packageName,
                        label.isEmpty() ? packageName : label, details.subText, details.title, details.text,
                        details.bigTitle, details.body, picture, state);
                synchronized (LOCK) {
                    List<Entry> entries = readLocked(app);
                    entries.add(0, entry);
                    writeLocked(app, entries);
                }
                broadcastChanged(app);
            }
        });
    }

    /** The server has the notification with this key. Acks arriving together are written once. */
    static void markSent(Context context, String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        final Context app = context.getApplicationContext();
        synchronized (PENDING_SENT) {
            PENDING_SENT.add(key);
            if (sentFlushQueued) {
                return;
            }
            sentFlushQueued = true;
        }
        onWriter(app, new Runnable() {
            @Override
            public void run() {
                Set<String> keys;
                synchronized (PENDING_SENT) {
                    keys = new HashSet<>(PENDING_SENT);
                    PENDING_SENT.clear();
                    sentFlushQueued = false;
                }
                boolean changed = false;
                synchronized (LOCK) {
                    List<Entry> entries = readLocked(app);
                    for (int i = 0; i < entries.size(); i++) {
                        Entry entry = entries.get(i);
                        if (keys.remove(entry.key) && !STATE_SENT.equals(entry.state)) {
                            entries.set(i, entry.withState(STATE_SENT));
                            changed = true;
                        }
                    }
                    if (changed) {
                        writeLocked(app, entries);
                    }
                }
                // What is left was acknowledged before its entry was written (or after it
                // was cleared); remember it for the entry that may still be on its way.
                for (String early : keys) {
                    EARLY_ACKS.remove(early);
                    EARLY_ACKS.add(early);
                }
                Iterator<String> oldest = EARLY_ACKS.iterator();
                while (EARLY_ACKS.size() > EARLY_ACK_MEMORY && oldest.hasNext()) {
                    oldest.next();
                    oldest.remove();
                }
                if (changed) {
                    broadcastChanged(app);
                }
            }
        });
    }

    /** The outbox was full and threw these away before they were sent. */
    static void markDropped(Context context, final List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        final Context app = context.getApplicationContext();
        final Set<String> dropped = new HashSet<>(keys);
        onWriter(app, new Runnable() {
            @Override
            public void run() {
                boolean changed = false;
                synchronized (LOCK) {
                    List<Entry> entries = readLocked(app);
                    for (int i = 0; i < entries.size(); i++) {
                        Entry entry = entries.get(i);
                        if (entry.queued() && dropped.contains(entry.key)) {
                            entries.set(i, entry.withState(STATE_DROPPED));
                            changed = true;
                        }
                    }
                    if (changed) {
                        writeLocked(app, entries);
                    }
                }
                if (changed) {
                    broadcastChanged(app);
                }
            }
        });
    }

    /** Removes one entry from the phone; the server keeps its copy. */
    static void removeById(Context context, final String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        final Context app = context.getApplicationContext();
        onWriter(app, new Runnable() {
            @Override
            public void run() {
                boolean removed = false;
                synchronized (LOCK) {
                    List<Entry> entries = readLocked(app);
                    for (int i = 0; i < entries.size(); i++) {
                        if (id.equals(entries.get(i).id)) {
                            entries.remove(i);
                            removed = true;
                            break;
                        }
                    }
                    if (removed) {
                        writeLocked(app, entries);
                    }
                }
                // Broadcast either way: the page hid the card when it was swiped away.
                broadcastChanged(app);
            }
        });
    }

    /** Empties the phone's copy; the server keeps its own. */
    static void clear(Context context) {
        final Context app = context.getApplicationContext();
        onWriter(app, new Runnable() {
            @Override
            public void run() {
                synchronized (LOCK) {
                    writeLocked(app, new ArrayList<Entry>());
                }
                broadcastChanged(app);
            }
        });
    }

    /** Every entry, newest first. Reads the file: call it off the main thread. */
    static List<Entry> read(Context context) {
        synchronized (LOCK) {
            return readLocked(context.getApplicationContext());
        }
    }

    static File imageFile(Context context, Entry entry) {
        if (entry == null || entry.imageFileName.isEmpty()) {
            return null;
        }
        File file = new File(imageDir(context.getApplicationContext()), entry.imageFileName);
        return file.isFile() ? file : null;
    }

    // ------------------------------------------------------------
    //  Pictures
    // ------------------------------------------------------------

    /** Saves the notification's picture as a JPEG no larger than the history shows it. */
    private static String savePicture(final Context app, final NotificationDetails.Picture picture, long shownAt) {
        if (picture == null) {
            return "";
        }
        Future<Bitmap> loading = PICTURE_LOADER.submit(new Callable<Bitmap>() {
            @Override
            public Bitmap call() {
                return picture.load(app);
            }
        });
        Bitmap source;
        try {
            source = loading.get(PICTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            loading.cancel(true);
            LogStore.append(app, "notification", "Backup history picture skipped: the app took too long to provide it");
            return "";
        } catch (Exception e) {
            return "";
        }
        if (source == null) {
            return "";
        }
        Bitmap output = null;
        try {
            output = opaqueAndFitted(source);
            String name = IMAGE_PREFIX + shownAt + "-" + UUID.randomUUID().toString() + ".jpg";
            File dir = imageDir(app);
            File target = new File(dir, name);
            File temp = new File(dir, name + ".tmp");
            try (FileOutputStream out = new FileOutputStream(temp, false)) {
                if (!output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    throw new IllegalStateException("JPEG encoder refused the picture");
                }
                out.flush();
                out.getFD().sync();
            }
            if (!temp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
                return "";
            }
            return name;
        } catch (Exception | OutOfMemoryError e) {
            LogStore.append(app, "notification", "Backup history picture not saved: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return "";
        } finally {
            // Only recycle what was made here; the source belongs to the notification.
            if (output != null && output != source) {
                output.recycle();
            }
        }
    }

    /** JPEG has no transparency, so transparent pixels are laid on white rather than black. */
    private static Bitmap opaqueAndFitted(Bitmap original) {
        Bitmap source = original;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
                && source.getConfig() == Bitmap.Config.HARDWARE) {
            source = source.copy(Bitmap.Config.ARGB_8888, false);
            if (source == null) {
                throw new IllegalStateException("could not copy a hardware bitmap");
            }
        }
        int width = source.getWidth();
        int height = source.getHeight();
        float scale = Math.min(1f, NotificationDetails.MAX_PICTURE_EDGE / (float) Math.max(width, height));
        int outWidth = Math.max(1, Math.round(width * scale));
        int outHeight = Math.max(1, Math.round(height * scale));
        if (scale >= 1f && !source.hasAlpha()) {
            return source;
        }
        Bitmap output = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        canvas.drawColor(Color.WHITE);
        android.graphics.Rect dst = new android.graphics.Rect(0, 0, outWidth, outHeight);
        canvas.drawBitmap(source, null, dst, new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
        if (source != original) {
            source.recycle();
        }
        return output;
    }

    // ------------------------------------------------------------
    //  File
    // ------------------------------------------------------------

    private static List<Entry> readLocked(Context context) {
        ArrayList<Entry> entries = new ArrayList<>();
        File file = historyFile(context);
        if (!file.exists()) {
            return entries;
        }
        try {
            StringBuilder raw = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    raw.append(line);
                }
            }
            JSONArray array = new JSONArray(raw.toString());
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null || object.optString("id", "").isEmpty()) {
                    continue;
                }
                entries.add(new Entry(
                        object.optString("id", ""),
                        object.optString("key", ""),
                        object.optLong("ts", 0L),
                        object.optString("package", ""),
                        object.optString("source", ""),
                        object.optString("sub", ""),
                        object.optString("title", ""),
                        object.optString("text", ""),
                        object.optString("big_title", ""),
                        object.optString("body", ""),
                        object.optString("image_file", ""),
                        object.optString("state", STATE_QUEUED)));
            }
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
        return entries;
    }

    /** Writes the list, keeping the newest {@link #MAX_ENTRIES} and their newest {@link #MAX_PICTURES} pictures. */
    private static void writeLocked(Context context, List<Entry> entries) {
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(entries.size() - 1);
        }
        int pictures = 0;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (!entry.imageFileName.isEmpty() && ++pictures > MAX_PICTURES) {
                entries.set(i, entry.withoutImage());
            }
        }
        JSONArray array = new JSONArray();
        try {
            for (Entry entry : entries) {
                JSONObject object = new JSONObject();
                object.put("id", entry.id);
                object.put("key", entry.key);
                object.put("ts", entry.timestampMillis);
                object.put("package", entry.packageName);
                object.put("source", entry.source);
                object.put("sub", entry.subText);
                object.put("title", entry.title);
                object.put("text", entry.text);
                object.put("big_title", entry.bigTitle);
                object.put("body", entry.body);
                object.put("image_file", entry.imageFileName);
                object.put("state", entry.state);
                array.put(object);
            }
        } catch (Exception ignored) {
            return;
        }
        if (writeAtomically(context, array.toString())) {
            pruneImages(context, entries);
        }
    }

    private static boolean writeAtomically(Context context, String content) {
        File target = historyFile(context);
        File temp = new File(context.getFilesDir(), HISTORY_TMP_FILE);
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (Exception ignored) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        if (target.exists() && !target.delete()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        if (!temp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        return true;
    }

    /** Deletes picture files no entry points at any more (and any half-written ones). */
    private static void pruneImages(Context context, List<Entry> entries) {
        Set<String> keep = new HashSet<>();
        for (Entry entry : entries) {
            if (!entry.imageFileName.isEmpty()) {
                keep.add(entry.imageFileName);
            }
        }
        File[] files = imageDir(context).listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isFile() && !keep.contains(file.getName())) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static File historyFile(Context context) {
        return new File(context.getFilesDir(), HISTORY_FILE);
    }

    private static File imageDir(Context context) {
        File dir = new File(context.getFilesDir(), IMAGE_DIR);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static void broadcastChanged(Context context) {
        Intent intent = new Intent(ACTION_CHANGED);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }

    private static String cleanImageFileName(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty() || text.contains("/") || text.contains("\\") || !text.startsWith(IMAGE_PREFIX)) {
            return "";
        }
        return text;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static void onWriter(final Context app, final Runnable task) {
        WRITER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    LogStore.append(app, "notification", "Backup history update failed: "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        });
    }

    private static ThreadFactory daemon(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, name);
                thread.setDaemon(true);
                return thread;
            }
        };
    }
}
