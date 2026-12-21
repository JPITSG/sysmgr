package com.jpitsg.sysman;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What syncing sent, received and couldn't do, shown as History on the Calendar &amp; Contacts page.
 * Anything that is replaced or removed on either side is saved in here first, with all its details,
 * and stays for 30 days.
 *
 * <p>It lives in the folder Android leaves out of backups, and so does this app's own Backup: a
 * restore must neither bring old entries back nor wipe newer ones. The list is one file with a line
 * per entry, so that adding one never rewrites the others; where an entry comes up twice, the later
 * line counts. The saved copies, which can hold pictures, are files of their own.
 */
final class DavHistoryStore {
    static final String ACTION_CHANGED = "com.jpitsg.sysman.action.SYNC_HISTORY_CHANGED";
    static final long KEEP_MILLIS = 30L * 24 * 60 * 60_000;
    /** How many are kept. Saved copies don't give way to mere notes, so these go first. */
    static final int MAX_ENTRIES = 1000;
    /** Far more copies than a person would lose in 30 days. It only keeps them from growing without end. */
    static final int MAX_COPIES = 5000;

    // What can be done with the copy of an entry.
    /** Bring back a deleted item, on the server and here. */
    static final String RESTORE = "restore";
    /** Put the user's own version of some details back, in place of the server's. */
    static final String USE_MINE = "mine";
    /** Put some details back to what they were before they were changed on this phone. */
    static final String UNDO = "undo";

    private static final String FILE = "sync-history.jsonl";
    private static final String COPIES = "sync-copies";
    private static final Object LOCK = new Object();
    /** Every entry by ID, the oldest first. */
    private static LinkedHashMap<String, Entry> cached;
    private static int lines;

    static final class Entry {
        final String id;
        final long timestampMillis;
        /** Where it happened; "" in entries made before changes could be sent. */
        final String accountId;
        final String placeUri;
        /** The calendar or address book, as it was called. */
        final String place;
        final boolean calendar;
        /** What the item is called on the server, or "". */
        String file;
        final String title;
        final String detail;
        /** What has become of the action, as a sentence of its own, or "". */
        String outcome = "";
        /** One of the above, or "". */
        String action = "";
        /** Which details the action is about. Null when it can't be told, or when it is about the whole item. */
        Set<String> details;
        /** Whether there is a saved copy to look at. */
        boolean copy;
        /** Saved before something is sent, and not to be seen until it has arrived. */
        boolean pending;
        /** For a restore that was asked for and hasn't happened yet: what the item will be called then. */
        String newFile = "";
        long since;
        int failures;

        Entry(String accountId, DavAccounts.Place place, String file, String title, String detail) {
            this(UUID.randomUUID().toString(), System.currentTimeMillis(), accountId, place.uri, place.name,
                    place.isCalendar(), file, title, detail);
        }

        /** For the user's version of something they were asked about. */
        Entry(DavQuestions.Question question, String detail) {
            this(UUID.randomUUID().toString(), System.currentTimeMillis(), question.accountId, question.placeUri,
                    question.placeName, question.calendar, question.file(), question.title, detail);
        }

        private Entry(String id, long timestampMillis, String accountId, String placeUri, String place,
                      boolean calendar, String file, String title, String detail) {
            this.id = id;
            this.timestampMillis = timestampMillis;
            this.accountId = accountId;
            this.placeUri = placeUri;
            this.place = place;
            this.calendar = calendar;
            this.file = file;
            this.title = title;
            this.detail = detail;
        }

        private Entry same() {
            Entry out = new Entry(id, timestampMillis, accountId, placeUri, place, calendar, file, title, detail);
            out.outcome = outcome;
            out.action = action;
            out.details = details == null ? null : new LinkedHashSet<>(details);
            out.copy = copy;
            out.pending = pending;
            out.newFile = newFile;
            out.since = since;
            out.failures = failures;
            return out;
        }

        private boolean in(String account, String uri) {
            return accountId.equals(account) && (uri == null || placeUri.equals(uri));
        }

        /** Everything there is to say about it. */
        String text() {
            return outcome.isEmpty() ? detail : detail + ". " + outcome;
        }
    }

    /** Changes an entry as it is stored right now. */
    interface Change {
        void apply(Entry entry);
    }

    private DavHistoryStore() {
    }

    // ------------------------------------------------------------
    //  Adding and changing
    // ------------------------------------------------------------

    /**
     * Adds an entry and makes sure it reached the disk. When this fails, nothing may be replaced or
     * removed.
     *
     * @param copy from {@link DavCopy}, or "" when nothing is lost
     */
    static void add(Context context, Entry entry, String copy) throws IOException {
        add(context, Collections.singletonList(entry), copy);
    }

    /** Adds entries without copies, all at once. */
    static void add(Context context, List<Entry> entries) throws IOException {
        if (!entries.isEmpty()) {
            add(context, entries, "");
        }
    }

    private static void add(Context context, List<Entry> entries, String copy) throws IOException {
        synchronized (LOCK) {
            load(context);
            if (!copy.isEmpty()) {
                saveCopy(context, entries.get(0).id, copy);
                entries.get(0).copy = true;
            }
            append(context, entries);
            for (Entry entry : entries) {
                cached.put(entry.id, entry.same());
            }
            trimLocked(context);
        }
        changed(context);
    }

    /** Returns false when there is no such entry any more. */
    static boolean change(Context context, String id, Change change) throws IOException {
        synchronized (LOCK) {
            load(context);
            Entry entry = cached.get(id);
            if (entry == null) {
                return false;
            }
            Entry next = entry.same();
            change.apply(next);
            append(context, Collections.singletonList(next));
            cached.put(id, next);
        }
        changed(context);
        return true;
    }

    /** What was saved for has happened, so it shows from now on. */
    static void arrived(Context context, String id) throws IOException {
        synchronized (LOCK) {
            load(context);
            if (!cached.containsKey(id) || !cached.get(id).pending) {
                return;
            }
        }
        change(context, id, new Change() {
            @Override
            public void apply(Entry entry) {
                entry.pending = false;
            }
        });
    }

    /** What was saved for has never happened. */
    static void dropped(Context context, String id) throws IOException {
        synchronized (LOCK) {
            load(context);
            if (cached.containsKey(id) && cached.get(id).pending) {
                removeLocked(context, Collections.singletonList(id));
            }
        }
    }

    /**
     * An item has come back, or been deleted once more. It can be restored only once, or it would be
     * there twice, so earlier entries about it stop offering that.
     */
    static void settled(Context context, String accountId, String placeUri, String file) throws IOException {
        List<Entry> changed = new ArrayList<>();
        synchronized (LOCK) {
            load(context);
            for (Entry entry : cached.values()) {
                if (entry.in(accountId, placeUri) && entry.file.equals(file) && entry.action.equals(RESTORE)
                        && !entry.pending && entry.newFile.isEmpty()) {
                    entry.action = "";
                    changed.add(entry);
                }
            }
            append(context, changed);
        }
        if (!changed.isEmpty()) {
            changed(context);
        }
    }

    /** An item goes by another name now. What can be done with its entries can be done with it all the same. */
    static void renamed(Context context, String accountId, String placeUri, String from, String to) throws IOException {
        synchronized (LOCK) {
            load(context);
            List<Entry> changed = new ArrayList<>();
            for (Entry entry : cached.values()) {
                if (entry.in(accountId, placeUri) && entry.file.equals(from)) {
                    entry.file = to;
                    changed.add(entry);
                }
            }
            append(context, changed);
        }
    }

    /** The entries of a calendar or address book that nobody has seen yet. */
    static List<String> pending(Context context, String accountId, String placeUri) {
        List<String> out = new ArrayList<>();
        synchronized (LOCK) {
            load(context);
            for (Entry entry : cached.values()) {
                if (entry.pending && entry.in(accountId, placeUri)) {
                    out.add(entry.id);
                }
            }
        }
        return out;
    }

    /**
     * Nothing more will be heard of a calendar or address book, so what was on its way counts as
     * arrived, and nothing is left to be restored there.
     *
     * @param placeUri null for everything of the account
     */
    static void close(Context context, String accountId, String placeUri) {
        synchronized (LOCK) {
            load(context);
            List<Entry> changed = new ArrayList<>();
            for (Entry entry : cached.values()) {
                if (entry.in(accountId, placeUri) && (entry.pending || !entry.newFile.isEmpty())) {
                    entry.pending = false;
                    entry.newFile = "";
                    changed.add(entry);
                }
            }
            try {
                append(context, changed);
            } catch (IOException e) {
                LogStore.append(context, "sync", "The sync history can't be saved: " + e.getMessage());
            }
        }
        changed(context);
    }

    /** Takes one entry off the list, unless what it is about isn't over yet; see {@link #clear}. */
    static void remove(Context context, String id) {
        synchronized (LOCK) {
            load(context);
            Entry entry = cached.get(id);
            if (entry != null && !entry.pending && entry.newFile.isEmpty()) {
                removeLocked(context, Collections.singletonList(id));
            }
        }
        changed(context);
    }

    /** Empties the list. What is on its way to the server, or back there, isn't over yet and stays. */
    static void clear(Context context) {
        synchronized (LOCK) {
            load(context);
            List<String> gone = new ArrayList<>();
            for (Entry entry : cached.values()) {
                if (!entry.pending && entry.newFile.isEmpty()) {
                    gone.add(entry.id);
                }
            }
            removeLocked(context, gone);
            rewrite(context);
        }
        changed(context);
    }

    // ------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------

    /** Every entry there is to see, newest first. Reads files: call it off the main thread. */
    static List<Entry> read(Context context) {
        List<Entry> out = new ArrayList<>();
        synchronized (LOCK) {
            load(context);
            trimLocked(context);
            for (Entry entry : cached.values()) {
                if (!entry.pending) {
                    out.add(entry.same());
                }
            }
        }
        Collections.reverse(out);
        return out;
    }

    static Entry find(Context context, String id) {
        synchronized (LOCK) {
            load(context);
            Entry entry = cached.get(id);
            return entry == null ? null : entry.same();
        }
    }

    /** The restores the user has asked for in one calendar or address book. */
    static List<Entry> restores(Context context, String accountId, String placeUri) {
        List<Entry> out = new ArrayList<>();
        synchronized (LOCK) {
            load(context);
            for (Entry entry : cached.values()) {
                if (!entry.newFile.isEmpty() && entry.in(accountId, placeUri)) {
                    out.add(entry.same());
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------
    //  Copies
    // ------------------------------------------------------------

    private static File copyFile(Context context, String id) {
        return new File(new File(context.getApplicationContext().getNoBackupFilesDir(), COPIES), id + ".json");
    }

    /** Saves a copy under the ID of an entry or question, safely on the disk. */
    static void saveCopy(Context context, String id, String copy) throws IOException {
        File target = copyFile(context, id);
        File folder = target.getParentFile();
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IOException("No folder for copies");
        }
        File temp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            out.write(copy.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw e;
        }
        if (!temp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw new IOException("The copy couldn't be saved");
        }
    }

    /** Null when there is none, or when it can't be read. */
    static DavCopy copy(Context context, String id) {
        File file = copyFile(context, id);
        if (!file.exists()) {
            return null;
        }
        try {
            return DavCopy.read(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | OutOfMemoryError e) {
            LogStore.append(context, "sync", "A saved copy can't be read: " + e.getClass().getSimpleName());
            return null;
        }
    }

    static void deleteCopy(Context context, String id) {
        //noinspection ResultOfMethodCallIgnored
        copyFile(context, id).delete();
    }

    /** Copies that neither an entry nor a question knows of, left behind when the app was stopped in between. */
    private static void deleteStrays(Context context) {
        File[] files = copyFile(context, "").getParentFile().listFiles();
        Set<String> known = new HashSet<>(cached.keySet());
        known.addAll(DavQuestions.ids(context));
        for (File file : files == null ? new File[0] : files) {
            int dot = file.getName().indexOf('.');
            if (!known.contains(dot < 0 ? file.getName() : file.getName().substring(0, dot))
                    && System.currentTimeMillis() - file.lastModified() > 60 * 60_000L) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    // ------------------------------------------------------------
    //  The file
    // ------------------------------------------------------------

    /** What has to go from a list that begins with the oldest. */
    static List<String> outdated(Collection<Entry> entries, long now) {
        List<Entry> list = new ArrayList<>(entries);
        int copies = 0;
        for (Entry entry : list) {
            copies += entry.copy && entry.timestampMillis >= now - KEEP_MILLIS ? 1 : 0;
        }
        int roomForNotes = Math.max(0, MAX_ENTRIES - copies);
        int roomForCopies = MAX_COPIES;
        List<String> out = new ArrayList<>();
        for (int i = list.size() - 1; i >= 0; i--) {
            Entry entry = list.get(i);
            boolean busy = entry.pending || !entry.newFile.isEmpty();
            if (!busy && (entry.timestampMillis < now - KEEP_MILLIS
                    || (entry.copy ? roomForCopies-- : roomForNotes--) <= 0)) {
                out.add(entry.id);
            }
        }
        return out;
    }

    private static void trimLocked(Context context) {
        List<String> outdated = outdated(cached.values(), System.currentTimeMillis());
        if (!outdated.isEmpty()) {
            removeLocked(context, outdated);
        }
        if (lines > 2 * cached.size() + 200) {
            rewrite(context);
        }
    }

    private static void removeLocked(Context context, List<String> ids) {
        StringBuilder text = new StringBuilder("\n");
        int removed = 0;
        for (String id : ids) {
            Entry entry = cached.remove(id);
            if (entry != null) {
                text.append("{\"id\":").append(JSONObject.quote(id)).append(",\"gone\":true}\n");
                removed++;
                if (entry.copy) {
                    deleteCopy(context, id);
                }
            }
        }
        if (removed > 0) {
            try {
                write(context, text.toString(), removed);
            } catch (IOException e) {
                LogStore.append(context, "sync", "The sync history can't be saved: " + e.getMessage());
            }
        }
    }

    private static void append(Context context, List<Entry> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }
        // Starts on a new line, in case a crash cut the last one short.
        StringBuilder text = new StringBuilder("\n");
        for (Entry entry : entries) {
            text.append(line(entry)).append('\n');
        }
        write(context, text.toString(), entries.size());
    }

    private static void write(Context context, String text, int count) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file(context), true)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        lines += count;
    }

    private static String line(Entry entry) {
        try {
            JSONObject object = new JSONObject().put("id", entry.id).put("ts", entry.timestampMillis)
                    .put("account", entry.accountId).put("uri", entry.placeUri).put("place", entry.place)
                    .put("calendar", entry.calendar).put("file", entry.file).put("title", entry.title)
                    .put("detail", entry.detail).put("outcome", entry.outcome).put("action", entry.action)
                    .put("saved", entry.copy);
            if (entry.details != null) {
                object.put("details", new JSONArray(entry.details));
            }
            if (entry.pending) {
                object.put("pending", true);
            }
            if (!entry.newFile.isEmpty()) {
                object.put("new_file", entry.newFile).put("since", entry.since).put("failures", entry.failures);
            }
            return object.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void load(Context context) {
        if (cached != null) {
            return;
        }
        cached = new LinkedHashMap<>();
        lines = 0;
        boolean older = false;
        File file = file(context);
        if (file.exists()) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isEmpty()) {
                        lines++;
                        older |= read(context, line);
                    }
                }
            } catch (IOException e) {
                LogStore.append(context, "sync", "The sync history can't be read: " + e.getMessage());
            }
        }
        if (older) {
            rewrite(context);
        }
        deleteStrays(context);
    }

    /** Takes in one line. True when it came from the first version, which kept the copies in here. */
    private static boolean read(Context context, String line) {
        try {
            JSONObject object = new JSONObject(line);
            String id = object.getString("id");
            if (object.optBoolean("gone")) {
                cached.remove(id);
                return false;
            }
            Entry entry = new Entry(id, object.getLong("ts"), object.optString("account"), object.optString("uri"),
                    object.optString("place"), object.optBoolean("calendar"), object.optString("file"),
                    object.optString("title"), object.optString("detail"));
            entry.outcome = object.optString("outcome");
            entry.action = object.optString("action");
            entry.copy = object.optBoolean("saved");
            entry.pending = object.optBoolean("pending");
            entry.newFile = object.optString("new_file");
            entry.since = object.optLong("since");
            entry.failures = object.optInt("failures");
            JSONArray details = object.optJSONArray("details");
            if (details != null) {
                entry.details = new LinkedHashSet<>();
                for (int i = 0; i < details.length(); i++) {
                    entry.details.add(details.getString(i));
                }
            }
            String inside = object.optString("copy");
            if (inside.isEmpty()) {
                cached.put(id, entry);
                return false;
            }
            saveCopy(context, id, inside);
            Entry moved = new Entry(id, entry.timestampMillis, "", "", entry.place,
                    inside.contains("\"type\":\"" + DavClient.KIND_CALENDAR + "\""), "", entry.title, entry.detail);
            moved.copy = true;
            cached.put(id, moved);
            return true;
        } catch (JSONException | IOException ignored) {
            // A line cut short by a crash; the others are fine.
            return false;
        }
    }

    private static void rewrite(Context context) {
        File target = file(context);
        File temp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            for (Map.Entry<String, Entry> entry : cached.entrySet()) {
                out.write((line(entry.getValue()) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return;
        }
        if (temp.renameTo(target)) {
            lines = cached.size();
        } else {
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
