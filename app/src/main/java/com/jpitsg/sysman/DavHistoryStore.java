package com.jpitsg.sysman;

import android.content.Context;
import android.content.Intent;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * What syncing added, changed, removed or put back, shown as History on the Calendar &amp; Contacts
 * page. Anything that disappears from the phone is saved in here first, with all its details, and
 * stays for 30 days.
 *
 * <p>It lives in the folder Android leaves out of backups, and so does this app's own Backup: a
 * restore must neither bring old entries back nor wipe newer ones. One line per entry, so that
 * adding one never rewrites the others.
 */
final class DavHistoryStore {
    static final String ACTION_CHANGED = "com.jpitsg.sysman.action.SYNC_HISTORY_CHANGED";
    static final long KEEP_MILLIS = 30L * 24 * 60 * 60_000;
    /** How many are kept. Saved copies don't give way to mere notes, so these go first. */
    static final int MAX_ENTRIES = 1000;
    /** Far more copies than a person would lose in 30 days. It only keeps the file from growing without end. */
    static final int MAX_COPIES = 5000;
    private static final String FILE = "sync-history.jsonl";
    private static final Object LOCK = new Object();

    static final class Entry {
        final String id;
        final long timestampMillis;
        /** The calendar or address book, as it was called. */
        final String place;
        final String title;
        final String detail;
        /** The event or contact as it was on the phone, or "" when nothing was lost. */
        final String copy;

        Entry(String place, String title, String detail, String copy) {
            this(UUID.randomUUID().toString(), System.currentTimeMillis(), place, title, detail, copy);
        }

        Entry(String id, long timestampMillis, String place, String title, String detail, String copy) {
            this.id = id;
            this.timestampMillis = timestampMillis;
            this.place = place;
            this.title = title;
            this.detail = detail;
            this.copy = copy;
        }
    }

    private DavHistoryStore() {
    }

    /** Adds entries and makes sure they reached the disk. When this fails, nothing may be removed. */
    static void append(Context context, List<Entry> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }
        // Starts on a new line, in case a crash cut the last one short.
        StringBuilder lines = new StringBuilder("\n");
        for (Entry entry : entries) {
            lines.append(line(entry)).append('\n');
        }
        synchronized (LOCK) {
            try (FileOutputStream out = new FileOutputStream(file(context), true)) {
                out.write(lines.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
        }
        changed(context);
    }

    /** Every entry, newest first. Reads the file: call it off the main thread. */
    static List<Entry> read(Context context) {
        synchronized (LOCK) {
            List<Entry> entries = readLocked(context);
            List<Entry> kept = trim(entries, System.currentTimeMillis());
            if (kept.size() < entries.size()) {
                writeLocked(context, kept);
            }
            Collections.reverse(kept);
            return kept;
        }
    }

    /** What stays of a list that begins with the oldest. */
    static List<Entry> trim(List<Entry> entries, long now) {
        int copies = 0;
        for (Entry entry : entries) {
            copies += entry.copy.isEmpty() || entry.timestampMillis < now - KEEP_MILLIS ? 0 : 1;
        }
        int roomForNotes = Math.max(0, MAX_ENTRIES - copies);
        int roomForCopies = MAX_COPIES;
        List<Entry> out = new ArrayList<>();
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            if (entry.timestampMillis >= now - KEEP_MILLIS
                    && (entry.copy.isEmpty() ? roomForNotes-- : roomForCopies--) > 0) {
                out.add(entry);
            }
        }
        Collections.reverse(out);
        return out;
    }

    static void removeById(Context context, String id) {
        synchronized (LOCK) {
            List<Entry> entries = readLocked(context);
            for (Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
                if (it.next().id.equals(id)) {
                    it.remove();
                }
            }
            writeLocked(context, entries);
        }
        changed(context);
    }

    static void clear(Context context) {
        synchronized (LOCK) {
            writeLocked(context, Collections.<Entry>emptyList());
        }
        changed(context);
    }

    private static String line(Entry entry) {
        try {
            JSONObject object = new JSONObject();
            object.put("id", entry.id);
            object.put("ts", entry.timestampMillis);
            object.put("place", entry.place);
            object.put("title", entry.title);
            object.put("detail", entry.detail);
            object.put("copy", entry.copy);
            return object.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Entry> readLocked(Context context) {
        List<Entry> out = new ArrayList<>();
        File file = file(context);
        if (!file.exists()) {
            return out;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    JSONObject object = new JSONObject(line);
                    out.add(new Entry(object.getString("id"), object.getLong("ts"), object.optString("place"),
                            object.optString("title"), object.optString("detail"), object.optString("copy")));
                } catch (JSONException ignored) {
                    // A line cut short by a crash; the others are fine.
                }
            }
        } catch (IOException e) {
            LogStore.append(context, "sync", "The sync history can't be read: " + e.getMessage());
        }
        return out;
    }

    private static void writeLocked(Context context, List<Entry> entries) {
        File target = file(context);
        File temp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            for (Entry entry : entries) {
                out.write((line(entry) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return;
        }
        if (!temp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getNoBackupFilesDir(), FILE);
    }

    private static void changed(Context context) {
        Intent intent = new Intent(ACTION_CHANGED);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }
}
