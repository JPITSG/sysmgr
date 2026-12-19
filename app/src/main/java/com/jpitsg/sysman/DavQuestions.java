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
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What only the user can decide. In this version that is one thing: a server that suddenly lists
 * far fewer events or contacts than before. They stay on the phone until the user has agreed to
 * lose them.
 *
 * <p>Kept on disk, so a question outlives a restart and its notification can be shown again.
 */
final class DavQuestions {
    private static final String FILE = "sync-questions.json";
    private static final Object LOCK = new Object();
    private static List<Question> cached;

    static final class Question {
        String accountId = "";
        String placeUri = "";
        String placeName = "";
        boolean calendar;
        /** Everything the server no longer lists. */
        final Set<String> files = new LinkedHashSet<>();
        /** The user said to remove them; the next sync does it. */
        boolean approved;

        Question copy() {
            Question out = new Question();
            out.accountId = accountId;
            out.placeUri = placeUri;
            out.placeName = placeName;
            out.calendar = calendar;
            out.files.addAll(files);
            out.approved = approved;
            return out;
        }

        String what() {
            return files.size() + (calendar ? files.size() == 1 ? " event" : " events"
                    : files.size() == 1 ? " contact" : " contacts");
        }
    }

    private DavQuestions() {
    }

    /** The questions still waiting for an answer, as copies: a sync may change them while they are shown. */
    static List<Question> open(Context context) {
        List<Question> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (!question.approved) {
                    out.add(question.copy());
                }
            }
        }
        return out;
    }

    /** What the user has agreed to lose in one calendar or address book. */
    static Set<String> approved(Context context, String accountId, String placeUri) {
        synchronized (LOCK) {
            for (Question question : readLocked(context)) {
                if (question.approved && question.accountId.equals(accountId) && question.placeUri.equals(placeUri)) {
                    return new LinkedHashSet<>(question.files);
                }
            }
        }
        return Collections.emptySet();
    }

    static void approve(Context context, Question answered) {
        synchronized (LOCK) {
            List<Question> questions = readLocked(context);
            for (Question question : questions) {
                if (question.accountId.equals(answered.accountId) && question.placeUri.equals(answered.placeUri)) {
                    // Exactly what was shown. Anything that went missing since is a new question.
                    question.files.clear();
                    question.files.addAll(answered.files);
                    question.approved = true;
                }
            }
            writeLocked(context, questions);
        }
        DavStateStore.changed(context);
    }

    /**
     * Records what the last comparison held back, or that nothing is any more. Returns true when
     * there is something the user hasn't been asked about yet.
     */
    static boolean update(Context context, String accountId, DavAccounts.Place place, List<String> held) {
        boolean asks = false;
        synchronized (LOCK) {
            List<Question> questions = readLocked(context);
            Question old = null;
            for (Iterator<Question> it = questions.iterator(); it.hasNext(); ) {
                Question question = it.next();
                if (question.accountId.equals(accountId) && question.placeUri.equals(place.uri)) {
                    old = question;
                    it.remove();
                }
            }
            if (old == null && held.isEmpty()) {
                return false;
            }
            if (!held.isEmpty()) {
                Question question = new Question();
                question.accountId = accountId;
                question.placeUri = place.uri;
                question.placeName = place.name;
                question.calendar = place.isCalendar();
                question.files.addAll(held);
                questions.add(question);
                asks = old == null || old.approved || !old.files.containsAll(held);
            }
            writeLocked(context, questions);
        }
        DavStateStore.changed(context);
        return asks;
    }

    /** Forgets the questions of an account, or of one of its calendars when {@code placeUri} is given. */
    static void remove(Context context, String accountId, String placeUri) {
        synchronized (LOCK) {
            List<Question> questions = readLocked(context);
            for (Iterator<Question> it = questions.iterator(); it.hasNext(); ) {
                Question question = it.next();
                if (question.accountId.equals(accountId) && (placeUri == null || question.placeUri.equals(placeUri))) {
                    it.remove();
                }
            }
            writeLocked(context, questions);
        }
        DavStateStore.changed(context);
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
                    JSONObject object = array.getJSONObject(i);
                    Question question = new Question();
                    question.accountId = object.getString("account");
                    question.placeUri = object.getString("place");
                    question.placeName = object.optString("name");
                    question.calendar = object.optBoolean("calendar");
                    question.approved = object.optBoolean("approved");
                    JSONArray files = object.getJSONArray("files");
                    for (int k = 0; k < files.length(); k++) {
                        question.files.add(files.getString(k));
                    }
                    out.add(question);
                }
            } catch (IOException | JSONException e) {
                // The next comparison asks again.
                LogStore.append(context, "sync", "Open questions can't be read: " + e.getMessage());
            }
        }
        cached = out;
        return out;
    }

    private static void writeLocked(Context context, List<Question> questions) {
        cached = questions;
        JSONArray array = new JSONArray();
        File target = file(context);
        File temp = new File(target.getPath() + ".tmp");
        try {
            for (Question question : questions) {
                array.put(new JSONObject().put("account", question.accountId).put("place", question.placeUri)
                        .put("name", question.placeName).put("calendar", question.calendar)
                        .put("approved", question.approved).put("files", new JSONArray(question.files)));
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
        }
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getNoBackupFilesDir(), FILE);
    }
}
