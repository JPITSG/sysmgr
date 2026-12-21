package com.jpitsg.sysman;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What only the user can decide. Nothing is lost while a question waits: whatever would be removed
 * stays, and the user's version of something that was changed on both sides is saved beside the
 * question, as the copies of {@link DavHistoryStore} are.
 *
 * <p>Kept on disk, so a question outlives a restart and its notification can be shown again.
 */
final class DavQuestions {
    /** The server suddenly lists far fewer. They stay on the phone until the user has agreed to lose them. */
    static final String GONE = "gone";
    /** Many were deleted on this phone. They stay on the server until the user has confirmed it. */
    static final String DELETED_HERE = "deleted_here";
    /** The same detail was changed on both sides. The phone shows the server's version. */
    static final String CLASH = "clash";
    /** An event with guests was changed here and deleted on the server. It stays deleted. */
    static final String DELETED_THERE = "deleted_there";

    // Answers that the next sync carries out.
    static final String REMOVE = "remove";
    static final String PUT_BACK = "put_back";
    static final String DELETE = "delete";
    static final String CREATE = "create";

    private static final String FILE = "sync-questions.json";
    private static final Object LOCK = new Object();
    private static List<Question> cached;

    static final class Question {
        final String id;
        final String type;
        final String accountId;
        final String placeUri;
        final String placeName;
        final boolean calendar;
        /** What it is about, by file name on the server. */
        final Set<String> files = new LinkedHashSet<>();
        /** What the event or contact is called, when it is about a single one. */
        String title = "";
        /** The details to choose between. */
        final Set<String> details = new LinkedHashSet<>();
        /** Another one whenever the question changes, so that nobody answers something they haven't seen. */
        String version = UUID.randomUUID().toString();
        /** What the next sync is to do, or "" while nobody has answered. */
        String answer = "";
        /** The name for an event that is created again. Chosen once, so that it can't become two. */
        String newFile = "";

        Question(String type, String accountId, DavAccounts.Place place, Collection<String> files) {
            this(UUID.randomUUID().toString(), type, accountId, place.uri, place.name, place.isCalendar());
            this.files.addAll(files);
        }

        private Question(String id, String type, String accountId, String placeUri, String placeName,
                         boolean calendar) {
            this.id = id;
            this.type = type;
            this.accountId = accountId;
            this.placeUri = placeUri;
            this.placeName = placeName;
            this.calendar = calendar;
        }

        private Question same() {
            Question out = new Question(id, type, accountId, placeUri, placeName, calendar);
            out.files.addAll(files);
            out.title = title;
            out.details.addAll(details);
            out.version = version;
            out.answer = answer;
            out.newFile = newFile;
            return out;
        }

        /** The one item it is about. */
        String file() {
            return files.isEmpty() ? "" : files.iterator().next();
        }

        /** Whether the user's version of the item is saved beside it. */
        boolean single() {
            return type.equals(CLASH) || type.equals(DELETED_THERE);
        }

        private boolean in(String account, String uri) {
            return accountId.equals(account) && (uri == null || placeUri.equals(uri));
        }
    }

    /** What one sync is to do, and what it has to leave alone. */
    static final class Plan {
        final DavSyncEngine.Decisions decisions = new DavSyncEngine.Decisions();
        /** The answers in there. One that is given while the sync runs is for the next one. */
        private final Set<String> answers = new HashSet<>();
    }

    private DavQuestions() {
    }

    // ------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------

    /** The questions still waiting for an answer, as copies: a sync may change them while they are shown. */
    static List<Question> open(Context context) {
        List<Question> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (question.answer.isEmpty()) {
                    out.add(question.same());
                }
            }
        }
        return out;
    }

    /** Every question, also those that were answered and wait for the next sync. */
    static List<Question> all(Context context) {
        List<Question> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                out.add(question.same());
            }
        }
        return out;
    }

    /** All questions about a calendar or address book, or an account when {@code placeUri} is null. */
    static List<Question> in(Context context, String accountId, String placeUri) {
        List<Question> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (question.in(accountId, placeUri)) {
                    out.add(question.same());
                }
            }
        }
        return out;
    }

    /** The question about one event or contact, or null. */
    static Question about(Context context, String accountId, String placeUri, String type, String file) {
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (question.type.equals(type) && question.in(accountId, placeUri) && question.files.contains(file)) {
                    return question.same();
                }
            }
        }
        return null;
    }

    static Question find(Context context, String id) {
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (question.id.equals(id)) {
                    return question.same();
                }
            }
        }
        return null;
    }

    static Set<String> ids(Context context) {
        Set<String> out = new HashSet<>();
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                out.add(question.id);
            }
        }
        return out;
    }

    static Plan plan(Context context, String accountId, String placeUri) {
        Plan plan = new Plan();
        DavSyncEngine.Decisions out = plan.decisions;
        for (Question question : in(context, accountId, placeUri)) {
            if (!question.answer.isEmpty()) {
                plan.answers.add(question.version);
            }
            if (question.type.equals(GONE) && !question.answer.isEmpty()) {
                (question.answer.equals(PUT_BACK) ? out.putBack : out.remove).addAll(question.files);
            } else if (question.type.equals(DELETED_HERE)) {
                (question.answer.isEmpty() ? out.asked : out.delete).addAll(question.files);
            } else if (question.type.equals(DELETED_THERE) && question.answer.equals(CREATE)) {
                out.again.addAll(question.files);
            }
        }
        return plan;
    }

    // ------------------------------------------------------------
    //  Changing
    // ------------------------------------------------------------

    /** Asks something new, or puts this in place of the question with the same ID. */
    static void save(Context context, Question question) throws IOException {
        synchronized (LOCK) {
            List<Question> next = copy(context);
            int at = next.size();
            for (int i = 0; i < next.size(); i++) {
                at = next.get(i).id.equals(question.id) ? i : at;
            }
            if (at < next.size()) {
                next.remove(at);
            }
            next.add(at, question.same());
            writeLocked(context, next);
        }
        DavStateStore.changed(context);
    }

    /**
     * Leaves an answer for the next sync. It goes for exactly what was shown: if there is more by
     * now, that is asked anew.
     */
    static void answer(Context context, Question shown, String answer) throws IOException {
        Question question = find(context, shown.id);
        if (question != null) {
            question.files.clear();
            question.files.addAll(shown.files);
            question.answer = answer;
            question.version = UUID.randomUUID().toString();
            save(context, question);
        }
    }

    static void remove(Context context, String id) {
        Set<String> ids = new HashSet<>();
        ids.add(id);
        remove(context, ids);
    }

    private static void remove(Context context, Set<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            List<Question> next = copy(context);
            for (Iterator<Question> it = next.iterator(); it.hasNext(); ) {
                if (ids.contains(it.next().id)) {
                    it.remove();
                }
            }
            try {
                writeLocked(context, next);
            } catch (IOException e) {
                // It comes back with the next start of the app, and is settled then.
                cached = next;
            }
        }
        for (String id : ids) {
            DavHistoryStore.deleteCopy(context, id);
        }
        DavStateStore.changed(context);
    }

    /** Forgets the questions about an account, or about one of its calendars when {@code placeUri} is given. */
    static void remove(Context context, String accountId, String placeUri) {
        Set<String> ids = new HashSet<>();
        for (Question question : in(context, accountId, placeUri)) {
            ids.add(question.id);
        }
        remove(context, ids);
    }

    /**
     * A sync has come to its end: the answers it had are carried out, except for what is unfinished,
     * and the deletions it held back on either side are to be asked about. Returns true when the user
     * hasn't been asked before.
     */
    static boolean finish(Context context, String accountId, DavAccounts.Place place, Plan plan,
                          DavSyncEngine.Result result) throws IOException {
        for (Question question : in(context, accountId, place.uri)) {
            boolean done = plan.answers.contains(question.version)
                    && Collections.disjoint(question.files, result.unfinished);
            if (done && (question.type.equals(DELETED_THERE) || question.type.equals(GONE) && result.unchanged)) {
                remove(context, question.id);
            }
        }
        // Unless something was compared, nobody knows what is gone from the server.
        boolean asks = !result.unchanged && update(context, accountId, place, plan, GONE, result.held,
                result.unfinished);
        return asks | update(context, accountId, place, plan, DELETED_HERE, result.heldDeletions, result.unfinished);
    }

    private static boolean update(Context context, String accountId, DavAccounts.Place place, Plan plan, String type,
                                  Collection<String> held, Set<String> unfinished) throws IOException {
        Question old = null;
        for (Question question : in(context, accountId, place.uri)) {
            old = question.type.equals(type) ? question : old;
        }
        boolean answered = old != null && !old.answer.isEmpty();
        if (answered && !plan.answers.contains(old.version)) {
            return false;
        }
        Set<String> open = new LinkedHashSet<>(answered ? old.files : Collections.<String>emptySet());
        open.retainAll(unfinished);
        if (held.isEmpty() && !open.isEmpty()) {
            // The answer still goes for these.
            old.files.retainAll(open);
            save(context, old);
            return false;
        }
        open.addAll(held);
        if (open.isEmpty()) {
            if (old != null) {
                remove(context, old.id);
            }
            return false;
        }
        if (old != null && !answered && old.files.equals(open)) {
            return false;
        }
        boolean asks = old == null || answered || !old.files.containsAll(open);
        // The same one with other items, so that an answer to what is on the screen still counts.
        Question question = old == null ? new Question(type, accountId, place, open) : old;
        question.files.clear();
        question.files.addAll(open);
        question.answer = "";
        question.version = UUID.randomUUID().toString();
        save(context, question);
        return asks;
    }

    /** An item goes by another name now. */
    static void renamed(Context context, String accountId, String placeUri, String from, String to) throws IOException {
        for (Question question : in(context, accountId, placeUri)) {
            if (question.files.remove(from)) {
                question.files.add(to);
                save(context, question);
            }
        }
    }

    // ------------------------------------------------------------
    //  The file
    // ------------------------------------------------------------

    private static List<Question> copy(Context context) {
        return new ArrayList<>(readLocked(context));
    }

    private static List<Question> readLocked(Context context) {
        if (cached != null) {
            return cached;
        }
        List<Question> out = new ArrayList<>();
        File file = file(context);
        if (file.exists()) {
            try {
                JSONArray array = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                for (int i = 0; i < array.length(); i++) {
                    out.add(read(array.getJSONObject(i)));
                }
            } catch (IOException | JSONException e) {
                // The next sync asks about deletions again. What clashed shows the server's version.
                LogStore.append(context, "sync", "Open questions can't be read: " + e.getMessage());
            }
        }
        cached = out;
        return out;
    }

    private static Question read(JSONObject object) throws JSONException {
        // The first version knew only one kind of question, and "approved" as its only answer.
        Question question = new Question(object.optString("id", UUID.randomUUID().toString()),
                object.optString("type", GONE), object.getString("account"), object.getString("place"),
                object.optString("name"), object.optBoolean("calendar"));
        question.answer = object.optString("answer", object.optBoolean("approved") ? REMOVE : "");
        question.title = object.optString("title");
        question.version = object.optString("version", question.version);
        question.newFile = object.optString("new_file");
        read(object.optJSONArray("files"), question.files);
        read(object.optJSONArray("details"), question.details);
        return question;
    }

    private static void read(JSONArray array, Set<String> out) throws JSONException {
        for (int i = 0; array != null && i < array.length(); i++) {
            out.add(array.getString(i));
        }
    }

    private static void writeLocked(Context context, List<Question> questions) throws IOException {
        JSONArray array = new JSONArray();
        File target = file(context);
        File temp = new File(target.getPath() + ".tmp");
        try {
            for (Question question : questions) {
                array.put(new JSONObject().put("id", question.id).put("type", question.type)
                        .put("account", question.accountId).put("place", question.placeUri)
                        .put("name", question.placeName).put("calendar", question.calendar)
                        .put("files", new JSONArray(question.files)).put("title", question.title)
                        .put("details", new JSONArray(question.details)).put("version", question.version)
                        .put("answer", question.answer).put("new_file", question.newFile));
            }
            try (FileOutputStream out = new FileOutputStream(temp, false)) {
                out.write(array.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (!temp.renameTo(target)) {
                throw new IOException("rename failed");
            }
        } catch (IOException | JSONException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            LogStore.append(context, "sync", "Open questions can't be saved: " + e.getMessage());
            throw new IOException("A question can't be saved", e);
        }
        cached = questions;
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getNoBackupFilesDir(), FILE);
    }
}
