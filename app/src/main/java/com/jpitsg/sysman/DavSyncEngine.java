package com.jpitsg.sysman;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps one calendar or address book on the phone in step with the server, in both directions.
 *
 * <p>It knows the server, the phone and the user only through {@link Server}, {@link Store} and
 * {@link Desk}, so the rules that matter can be tested against a pretend one of each:
 * <ul>
 *   <li>Only a complete list from the server can make something disappear from the phone, and only
 *       what was deleted on this phone is deleted on the server.</li>
 *   <li>Everything that is sent asks the server to take it only if the item is still the version
 *       it was made from. If it isn't, both changes are combined detail by detail; where the same
 *       detail was changed on both sides, the user chooses.</li>
 *   <li>What is about to be replaced on the server is saved to History first.</li>
 *   <li>Many deletions at once, on either side, wait for the user's word.</li>
 *   <li>It can be interrupted anywhere. Every item carries its own version tag and a
 *       {@link DavNote} while a change to it is on its way, and the collection's token is stored
 *       last, so the next run carries on where this one stopped.</li>
 * </ul>
 *
 * @param <C> what the phone keeps of one item
 */
final class DavSyncEngine<C> {
    /** Even when nothing seems to have changed, everything is compared this often. */
    static final long COMPARE_AGAIN_MILLIS = 7L * 24 * 60 * 60_000;
    /** More items gone from the server than this, and over a quarter of all, needs the user's word. */
    static final int GONE_LIMIT = 10;
    /** More deletions on the phone than this within a day need it, too. */
    static final int DELETION_LIMIT = 10;
    static final long DAY_MILLIS = 24L * 60 * 60_000;
    /** A change the server turns down this often isn't tried again. */
    static final int REFUSAL_LIMIT = 3;
    /** How often somebody else may be quicker before the rest is left to the next run. */
    private static final int ROUNDS = 5;

    // Why something couldn't be sent.
    static final int READ_ONLY = 1;
    /** The server said no. */
    static final int REFUSED = 2;
    /** The server's copy can't be changed without damaging something else in it. */
    static final int UNWRITABLE = 3;
    /** Others see only part of it, and sending that back would destroy the rest. */
    static final int CONFIDENTIAL = 4;
    /** It is in another calendar or address book now. */
    static final int MOVED = 5;
    /** The change was made before an update of this app, which can't tell what it was. */
    static final int UPDATED = 6;
    /** It was about an occurrence that the series doesn't have any more. */
    static final int NO_OCCURRENCE = 7;

    // ------------------------------------------------------------
    //  The server
    // ------------------------------------------------------------

    /** An event or contact as the server has it. */
    static final class Item {
        final String tag;
        final String text;
        /** Why it can't be used, or "". */
        final String damage;

        Item(String tag, String text) {
            this(tag, text, "");
        }

        private Item(String tag, String text, String damage) {
            this.tag = tag;
            this.text = text;
            this.damage = damage;
        }

        static Item damaged(String reason) {
            return new Item("", "", reason);
        }
    }

    /** What became of something that was to be changed on the server. */
    static final class Answer {
        static final int DONE = 0;
        /** It isn't the version that was expected, or isn't there. Nothing has changed. */
        static final int CHANGED = 1;
        /** The server doesn't want it. */
        static final int REFUSED = 2;

        final int outcome;
        /** The new version, or "" when the server didn't say. */
        final String tag;

        Answer(int outcome, String tag) {
            this.outcome = outcome;
            this.tag = tag;
        }
    }

    /** One calendar or address book on the server. */
    interface Server {
        /** The version tags of everything in it, by file name. Complete, or an exception. */
        Map<String, String> tags() throws IOException;

        int batchSize();

        /** Some items. One that is missing from the answer is gone; one that can't be used says so. */
        Map<String, Item> fetch(List<String> files) throws IOException;

        /** The server's very own text of an item, for changing it. Null only when it certainly isn't there. */
        Item original(String file) throws IOException;

        /** Replaces an item that is still the version {@code tag}; with "", creates one that isn't there yet. */
        Answer save(String file, String tag, String text) throws IOException;

        Answer delete(String file, String tag) throws IOException;

        /** Brings a deleted item back out of the server's own trash bin. False when that isn't possible. */
        boolean undelete(String file, String uid) throws IOException;

        /** Whether another calendar or address book of the account has the item now. */
        boolean elsewhere(String file, String uid) throws IOException;
    }

    // ------------------------------------------------------------
    //  The phone
    // ------------------------------------------------------------

    /** Something on the phone that the server doesn't know yet. */
    static final class Waiting {
        final long id;
        /** "" when it has never been given a name on the server. */
        final String file;
        final boolean deleted;
        /** Edited since it was last looked at. */
        final boolean touched;
        final DavNote note;

        Waiting(long id, String file, boolean deleted, boolean touched, DavNote note) {
            this.id = id;
            this.file = file;
            this.deleted = deleted;
            this.touched = touched;
            this.note = note;
        }

        boolean fresh() {
            return file.isEmpty() || note != null && note.fresh;
        }

        /** Whether it was given up on and nothing has happened to it since. */
        boolean stuck(boolean readOnly) {
            return !touched && note != null && note.waitsForever(readOnly);
        }
    }

    /** An item as it is on the phone. */
    static final class Local<C> {
        final long id;
        final String file;
        /** The version it was made from, or "" when that isn't certain. */
        final String tag;
        final C content;
        /** What the phone had when both were last in step. */
        final Fingerprint synced;
        /** What the server's text said then. The two differ where Android stores something its own way. */
        final Fingerprint known;
        final DavNote note;
        final boolean deleted;
        /** Changed since it was last in step. */
        final boolean touched;

        Local(long id, String file, String tag, C content, Fingerprint synced, Fingerprint known, DavNote note,
              boolean deleted, boolean touched) {
            this.id = id;
            this.file = file;
            this.tag = tag;
            this.content = content;
            this.synced = synced;
            this.known = known;
            this.note = note == null ? new DavNote() : note;
            this.deleted = deleted;
            this.touched = touched;
        }
    }

    /** What became of an item handed to the phone. */
    static final class Written<C> {
        static final int NEW = 0;
        static final int CHANGED = 1;
        /** Already like that on the phone. */
        static final int SAME = 2;
        /** Edited on the phone just now; the next run deals with it. */
        static final int BUSY = 3;
        /** Not an event or contact this app can show. */
        static final int UNUSABLE = 4;
        /** Deliberately left out, like a group stored as a contact. */
        static final int IGNORED = 5;

        final int outcome;
        final C content;
        /** The details in which the server's text differs from before. Null when that can't be told. */
        final Collection<String> details;
        /** What the self-check found, empty when nothing would be lost. */
        final List<String> problems;

        Written(int outcome) {
            this(outcome, null, null, null);
        }

        Written(int outcome, C content, Collection<String> details, List<String> problems) {
            this.outcome = outcome;
            this.content = content;
            this.details = details;
            this.problems = problems == null ? Collections.<String>emptyList() : problems;
        }
    }

    /** One calendar or address book on the phone. */
    interface Store<C> {
        State state() throws IOException;

        void saveState(State state) throws IOException;

        /** Everything that was changed here and isn't settled, as it stands right now. */
        List<Waiting> waiting() throws IOException;

        /**
         * Takes on one of them and reads it. In one step, Android's own mark is cleared, so that a
         * further edit shows, and a note takes its place, so that this one isn't forgotten. An item
         * that has no file name gets one. Null when there is no such item any more.
         */
        Local<C> claim(Waiting item) throws IOException;

        /** An item by its file name, as it is. Null when there is none. */
        Local<C> read(String file) throws IOException;

        void note(Local<C> item, DavNote note) throws IOException;

        /**
         * Writes down how far phone and server agree. Android's mark stays the way it is: an edit
         * made in the meantime still has to be sent.
         *
         * @param tag the version the phone now has, or "" for "fetch it again"
         * @param note null when nothing of this item is waiting any more
         */
        void mark(Local<C> item, Fingerprint synced, Fingerprint known, String tag, DavNote note) throws IOException;

        /** Takes back a deletion. The item is fetched again. */
        void restore(Local<C> item) throws IOException;

        /**
         * Gives an item another name, forgets the ID it was known by, and writes down its note, so
         * that it can be created on the server. Returns the new name.
         */
        String renew(Local<C> item) throws IOException;

        /** Removes an item from the phone. False when it was edited a moment ago and has to stay. */
        boolean remove(Local<C> item) throws IOException;

        /**
         * The version tag of every item by file name; "" where it has to be fetched again. Without
         * those that have never been on the server.
         */
        Map<String, String> tags() throws IOException;

        Written<C> write(String file, String tag, String text) throws IOException;
    }

    // ------------------------------------------------------------
    //  The user
    // ------------------------------------------------------------

    /** The user's version of some details, waiting for a decision. */
    static final class Question<C> {
        final C content;
        final Set<String> details;

        Question(C content, Set<String> details) {
            this.content = content;
            this.details = details;
        }
    }

    /**
     * The details of a question that are still open for an item as it is on the phone. What was edited
     * again since then is answered by that, and so is what reads like the user's version by now.
     *
     * <p>Null as long as the server's version isn't on the phone yet, because a sync was interrupted.
     * Then there is nothing to choose between: what the phone shows is about to be replaced. With
     * changes waiting to be sent, even an empty answer isn't the last word.
     */
    static <C> Set<String> open(DavFormat<C> format, Question<C> question, Local<C> item) {
        return item.tag.isEmpty() ? null : format.differing(unanswered(format, question, item.content,
                format.changes(item.synced, item.content)), question.content, item.content);
    }

    /** The details of a question that no later edit has settled. */
    private static <C> Set<String> unanswered(DavFormat<C> format, Question<C> question, C phone, Set<String> edits) {
        Set<String> out = new LinkedHashSet<>();
        for (String detail : question.details) {
            // An occurrence may have got another name since the user was asked.
            if (edits == null || format.answered(format.named(Collections.singleton(detail), question.content,
                    phone), edits).isEmpty()) {
                out.add(detail);
            }
        }
        return out;
    }

    /**
     * What is written down as the state in which both sides were in step, when some of the details on
     * the phone are the user's own. They have to be found again, whatever comes from the server.
     *
     * @param phone what the phone has
     * @param agreed what both sides have agreed on
     */
    static Fingerprint except(Set<String> own, Fingerprint phone, Fingerprint agreed) {
        Fingerprint out = phone.copy();
        for (String detail : phone.groups()) {
            // An occurrence that only has something of its own because of them is left out altogether.
            if (own.contains(detail) || !agreed.has(detail)) {
                out.copy(detail, agreed);
            }
        }
        return out;
    }

    /** Something deleted that the user wants back on the server. */
    static final class Restore<C> {
        /** The History entry it comes from. */
        final String entry;
        /** What it was called on the server. */
        final String file;
        /** What it is called if it has to be created again. Chosen once, so that it can't become two. */
        final String newFile;
        /** The server's own text, or "" when only the phone's copy is left. */
        final String text;
        final C content;
        /** When the user asked for it, and how often it has gone wrong since. */
        final long since;
        final int failures;

        Restore(String entry, String file, String newFile, String text, C content, long since, int failures) {
            this.entry = entry;
            this.file = file;
            this.newFile = newFile;
            this.text = text;
            this.content = content;
            this.since = since;
            this.failures = failures;
        }
    }

    /**
     * History and questions. Whatever is handed over here is on the disk when the call returns; only
     * what was received may be written together a little later.
     *
     * <p>An item can be brought back from History only once, or it would be there twice. So the
     * entry about its last deletion stops offering that as soon as there is a newer one, the user is
     * being asked about it, or it is back.
     */
    interface Desk<C> {
        /**
         * Saves the server's text before it is replaced, or deleted when {@code details} is null. If
         * this fails, nothing is sent. It only shows in History after {@link #arrived}.
         */
        String keep(String file, C content, Set<String> details, String original) throws IOException;

        /** Has no effect on an entry that was dropped. */
        void arrived(String entry) throws IOException;

        /** It never came to that. Has no effect on an entry that did arrive. */
        void dropped(String entry) throws IOException;

        /**
         * Drops every entry that hasn't arrived and that no item knows of. They are left behind when
         * the app is stopped right after saving one, before anything was sent.
         */
        void sweep(Set<String> known) throws IOException;

        /** An item made on this phone is on the server now. */
        void created(String file, C content) throws IOException;

        /**
         * Something this phone has just sent, the way it stands on the server now. If other people were
         * to be told about it by email, this text says whether that worked.
         *
         * @param sent the text as it was sent, or "" for an item that is new on the server
         */
        void delivered(String file, C content, String sent, String text) throws IOException;

        /**
         * Something came from the server. {@code details} is null for a new item. If the user has been
         * asked whether to create it again, that is settled now, and their version goes to History.
         */
        void received(String file, C content, Collection<String> details) throws IOException;

        /** An item was deleted on the server and is about to be removed here. */
        void removed(String file, C content) throws IOException;

        /** Edited here, deleted there: the edit wins. */
        void revived(String file, C content) throws IOException;

        /** An item goes by another name from now on, and everything that refers to it goes along. */
        void renamed(String from, String to) throws IOException;

        /** Deleted here, changed there: the change wins. */
        void returned(String file, C content, Collection<String> details) throws IOException;

        /**
         * A change couldn't be sent and is undone on the phone.
         *
         * @param details what was changed, or null when it was a deletion or can't be told
         */
        void notSent(String file, C content, Set<String> details, boolean deletion, int why) throws IOException;

        /** A new item couldn't be sent. It stays on the phone. */
        void notCreated(String file, C content, int why) throws IOException;

        /** What the user has been asked about an item, or null. */
        Question<C> question(String file) throws IOException;

        /** Asks, or changes what was asked. Without any details, the question is settled. */
        void ask(String file, C content, Set<String> details) throws IOException;

        /**
         * An event with guests was edited here and deleted there. It stays deleted unless the user says
         * so. Asked again while the question is open, this is a newer version of the same.
         */
        void askAboutDeleted(String file, C content) throws IOException;

        /** What the user has asked for in History, those first that have failed the least. */
        List<Restore<C>> restores() throws IOException;

        /** @param why 0 when it is back */
        void restored(Restore<C> restore, int why) throws IOException;

        /** It went wrong, though everything else works. It is tried again. */
        void restoreFailed(Restore<C> restore) throws IOException;
    }

    interface Progress {
        void onProgress(boolean sending, int done, int total);

        boolean stopped();
    }

    /** What the user has agreed to, by file name. */
    static final class Decisions {
        /** Gone from the server: remove them here, too. */
        final Set<String> remove = new HashSet<>();
        /** Gone from the server: put them back there. */
        final Set<String> putBack = new HashSet<>();
        /** Deleted here: delete them on the server. */
        final Set<String> delete = new HashSet<>();
        /** Deleted here, and the user hasn't answered yet. */
        final Set<String> asked = new HashSet<>();
        /**
         * Edited here and deleted there: create them again, whoever gets an email about it. Only for
         * those that are still on the phone, because they were edited while the question was asked.
         */
        final Set<String> again = new HashSet<>();
    }

    /** What is remembered about a collection. It is kept beside the data, so the two can't disagree. */
    static final class State {
        String token = "";
        long comparedAt;
        int version;
        /** When the server last took something from this phone. */
        long sentAt;
        /** When something was deleted on the server for this phone, during the last day. */
        final List<Long> deletions = new ArrayList<>();
        /** Items that can't be used, with the tag they had: there is no point in fetching those again. */
        final Map<String, String> unusable = new LinkedHashMap<>();
        /** Like {@link #unusable}, but left out on purpose and not worth mentioning. */
        final Map<String, String> ignored = new LinkedHashMap<>();
        /** Items in which the self-check found something, and what. */
        final Map<String, String> problems = new LinkedHashMap<>();

        static State read(String text) {
            State state = new State();
            for (String line : (text == null ? "" : text).split("\n")) {
                String[] parts = line.split("\t", -1);
                try {
                    for (int i = 1; i < parts.length; i++) {
                        parts[i] = URLDecoder.decode(parts[i], "UTF-8");
                    }
                    if (parts[0].equals("token")) {
                        state.token = parts[1];
                    } else if (parts[0].equals("compared")) {
                        state.comparedAt = Long.parseLong(parts[1]);
                    } else if (parts[0].equals("version")) {
                        state.version = Integer.parseInt(parts[1]);
                    } else if (parts[0].equals("sent")) {
                        state.sentAt = Long.parseLong(parts[1]);
                    } else if (parts[0].equals("deletion")) {
                        state.deletions.add(Long.parseLong(parts[1]));
                    } else if (parts[0].equals("unusable")) {
                        state.unusable.put(parts[1], parts[2]);
                    } else if (parts[0].equals("ignored")) {
                        state.ignored.put(parts[1], parts[2]);
                    } else if (parts[0].equals("problem")) {
                        state.problems.put(parts[1], parts[2]);
                    }
                } catch (Exception ignored) {
                    // A line that can't be read only costs a fresh comparison.
                }
            }
            return state;
        }

        String write() {
            StringBuilder out = new StringBuilder();
            line(out, "token", token);
            line(out, "compared", Long.toString(comparedAt));
            line(out, "version", Integer.toString(version));
            line(out, "sent", Long.toString(sentAt));
            for (Long deletion : deletions) {
                line(out, "deletion", Long.toString(deletion));
            }
            for (Map.Entry<String, String> entry : unusable.entrySet()) {
                line(out, "unusable", entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, String> entry : ignored.entrySet()) {
                line(out, "ignored", entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, String> entry : problems.entrySet()) {
                line(out, "problem", entry.getKey(), entry.getValue());
            }
            return out.toString();
        }

        private static void line(StringBuilder out, String name, String... values) {
            out.append(name);
            for (String value : values) {
                try {
                    out.append('\t').append(URLEncoder.encode(value, "UTF-8"));
                } catch (java.io.UnsupportedEncodingException e) {
                    throw new IllegalStateException(e);
                }
            }
            out.append('\n');
        }
    }

    static final class Result {
        /** True when the server had nothing new and nothing was compared. */
        boolean unchanged;
        // Received.
        int added;
        int changed;
        int removed;
        int unusable;
        // Sent.
        int created;
        int edited;
        int deleted;
        /** Brought back on the server, as the user asked for in History or in a question. */
        int restored;
        /** Turned down by the server, to be tried again. */
        int refused;
        /** Given up, and the user told. */
        int notSent;
        /** Items the server no longer lists, kept until the user has answered. */
        final List<String> held = new ArrayList<>();
        /** Items deleted on the phone, kept on the server until the user has answered. */
        final List<String> heldDeletions = new ArrayList<>();
        /** Items the user has decided about where that couldn't be carried out yet: sending was cut short. */
        final Set<String> unfinished = new HashSet<>();
        /** What went wrong while sending, when receiving worked all the same. */
        DavException trouble;
        /** Strange things that happened, for the log. */
        final List<String> log = new ArrayList<>();

        boolean sent() {
            return created + edited + deleted + restored > 0;
        }
    }

    private final Server server;
    private final Store<C> store;
    private final Desk<C> desk;
    private final DavFormat<C> format;
    private final Progress progress;
    /** Nothing may be changed on the server. */
    private final boolean readOnly;
    /** Somebody else's, so that the server may show only part of some items. */
    private final boolean shared;

    private long now;
    private State state;
    private Result result;
    private Decisions decisions;
    /** Something has come about on the server that the phone doesn't have yet. */
    private boolean look;
    /** What has reached the server in this run, by file name. "" stands for something new there. */
    private final Map<String, String> sentFiles = new HashMap<>();
    /** What is being sent, to know what it was when something fails. */
    private Local<C> suspect;
    private Restore<C> suspectRestore;

    DavSyncEngine(Server server, Store<C> store, Desk<C> desk, DavFormat<C> format, Progress progress,
                  boolean readOnly, boolean shared) {
        this.server = server;
        this.store = store;
        this.desk = desk;
        this.format = format;
        this.progress = progress;
        this.readOnly = readOnly;
        this.shared = shared;
    }

    /** @param token the collection's token, read before this is called */
    Result run(String token, Decisions decided, long time) throws IOException {
        now = time;
        decisions = decided;
        result = new Result();
        state = store.state();
        String before = state.write();
        boolean firstTime = state.comparedAt == 0;
        if (state.version != format.version()) {
            // A newer translation may cope with what the last one couldn't.
            state.unusable.clear();
            state.ignored.clear();
            state.version = format.version();
        }
        for (int i = state.deletions.size() - 1; i >= 0; i--) {
            if (Math.abs(now - state.deletions.get(i)) >= DAY_MILLIS) {
                state.deletions.remove(i);
            }
        }
        try {
            send();
        } catch (DavException e) {
            if (e.kind != DavException.TEMPORARY || progress.stopped()) {
                throw e;
            }
            // Receiving may work all the same: sometimes a server chokes on a single event.
            result.trouble = e;
        }
        receive(token, firstTime);
        if (result.trouble != null && suspect != null) {
            // Everything else works, so it may be that one item, which must not be in the way forever.
            failed(suspect, true);
        } else if (result.trouble != null && suspectRestore != null) {
            desk.restoreFailed(suspectRestore);
        }
        if (!state.write().equals(before)) {
            store.saveState(state);
        }
        return result;
    }

    // ------------------------------------------------------------
    //  Sending
    // ------------------------------------------------------------

    private void send() throws IOException {
        result.unfinished.addAll(decisions.putBack);
        result.unfinished.addAll(decisions.delete);
        result.unfinished.addAll(decisions.again);
        finishRestores();
        putBack();
        List<Waiting> deletions = new ArrayList<>();
        List<Waiting> edits = new ArrayList<>();
        List<Waiting> created = new ArrayList<>();
        Set<String> entries = new HashSet<>();
        Set<String> files = new HashSet<>();
        for (Waiting item : store.waiting()) {
            files.add(item.file);
            if (item.note != null) {
                entries.addAll(item.note.entries());
            }
            if (item.deleted) {
                deletions.add(item);
            } else if (!item.stuck(readOnly)) {
                (item.fresh() ? created : edits).add(item);
            }
        }
        desk.sweep(entries);
        result.unfinished.retainAll(files);
        if (!readOnly) {
            holdDeletions(deletions);
        }
        // What went wrong before goes last, so that it can't keep anything else from being sent.
        List<Waiting> all = new ArrayList<>();
        for (int again = 0; again < 2; again++) {
            for (List<Waiting> list : java.util.Arrays.asList(deletions, edits, created)) {
                for (Waiting item : list) {
                    if ((item.note != null && item.note.refusals > 0) == (again == 1)) {
                        all.add(item);
                    }
                }
            }
        }
        int done = 0;
        for (Waiting item : all) {
            checkStopped();
            progress.onProgress(true, done++, all.size());
            suspect = null;
            try {
                if (readOnly) {
                    undo(item);
                } else if (item.deleted) {
                    sendDeletion(item, decisions.delete.contains(item.file));
                } else {
                    sendChange(item);
                }
            } catch (DavException e) {
                if (concernsAll(e)) {
                    throw e;
                }
                broken(e);
            } catch (RuntimeException e) {
                broken(e);
            }
            result.unfinished.remove(item.file);
        }
        suspect = null;
        result.unfinished.clear();
        restore();
    }

    /** Whether something went wrong that isn't about the one item. */
    private static boolean concernsAll(DavException e) {
        return e.kind == DavException.TEMPORARY || e.kind == DavException.SIGN_IN || e.kind == DavException.OTHER_HOST;
    }

    /**
     * The user doesn't want something to be deleted after all. An edit from before may have reached the
     * server although nobody knows, so what it replaced stays in History.
     */
    static <C> void bringBack(Store<C> store, Desk<C> desk, Local<C> item) throws IOException {
        for (DavNote.Attempt attempt : item.note.attempts) {
            if (!attempt.deletion && !attempt.entry.isEmpty()) {
                desk.arrived(attempt.entry);
            }
        }
        store.restore(item);
    }

    /** One strange item must never keep all the others from syncing. */
    private void broken(Exception e) throws IOException {
        result.log.add("An item can't be sent: " + (e instanceof DavException ? e.getMessage()
                : e.getClass().getSimpleName()));
        if (suspect != null) {
            failed(suspect, false);
        }
    }

    /** Takes out the deletions that are too many to be sent without asking. */
    private void holdDeletions(List<Waiting> deletions) {
        List<Waiting> doubtful = new ArrayList<>();
        for (Waiting item : deletions) {
            // What never reached the server doesn't count: nothing is lost there. And what was already on
            // its way once isn't held back any more.
            if (!item.fresh() && !decisions.delete.contains(item.file)
                    && (item.note == null || !item.note.deleting())) {
                doubtful.add(item);
            }
        }
        boolean many = state.deletions.size() + doubtful.size() > DELETION_LIMIT;
        for (Waiting item : doubtful) {
            if (many || decisions.asked.contains(item.file)) {
                result.heldDeletions.add(item.file);
                deletions.remove(item);
            }
        }
    }

    /** An item on the phone compared with the server's copy as it is at this moment. */
    private final class Comparison {
        /** Null when the server has none. */
        Item original;
        /** Null also when the server's copy can't be read. */
        C server;
        Fingerprint there;
        Fingerprint synced;
        Fingerprint known;
        /** The details changed on the phone. Null when that can't be told. */
        Set<String> mine;
        /** The details changed on the server. */
        Set<String> theirs = Collections.emptySet();
        /** The phone has to fetch it again in any case: it says something the phone doesn't have yet. */
        boolean news;
    }

    private Comparison compare(Local<C> item) throws IOException {
        Comparison out = new Comparison();
        out.synced = item.synced.copy();
        out.known = item.known.copy();
        out.original = server.original(item.file);
        if (out.original != null && out.original.damage.isEmpty()) {
            try {
                out.server = format.toPhone(out.original.text);
                out.there = format.fingerprint(out.server);
            } catch (ContentLines.DamagedException | RuntimeException e) {
                out.server = null;
            }
        }
        for (DavNote.Attempt attempt : arrived(item.note, out.original)) {
            if (out.there != null && attempt.settle(out.synced, out.known, out.there)) {
                // It may have moved occurrences, which go by other names there now.
                out.news = true;
                result.edited++;
                if (!item.deleted && reportHomeless(item, attempt.homeless())) {
                    store.note(item, item.note);
                }
            }
        }
        if (out.there != null && !out.original.tag.equals(item.tag)) {
            out.theirs = format.changes(out.known, out.server);
            out.news |= out.theirs == null || !out.known.differences(out.there).isEmpty();
        }
        out.mine = out.theirs == null ? null : format.changes(out.synced, item.content);
        return out;
    }

    /**
     * The attempts that may have reached the server although no answer came. What they replaced
     * shows in History from now on, even if it can't be told for certain: better one copy too many.
     * The copies of those that certainly didn't are dropped right away.
     */
    private List<DavNote.Attempt> arrived(DavNote note, Item original) throws IOException {
        List<DavNote.Attempt> out = new ArrayList<>();
        for (DavNote.Attempt attempt : note.attempts) {
            boolean possible = attempt.mayHaveArrived(original == null ? null : original.tag);
            if (possible) {
                out.add(attempt);
            }
            if (attempt.entry.isEmpty()) {
                continue;
            }
            if (possible) {
                desk.arrived(attempt.entry);
            } else {
                desk.dropped(attempt.entry);
            }
        }
        return out;
    }

    /** Sends a new or changed item, and combines it with whatever the server has by now. */
    private void sendChange(Waiting waiting) throws IOException {
        String refusedTag = null;
        for (int round = 0; round < ROUNDS; round++) {
            checkStopped();
            Local<C> item = store.claim(waiting);
            suspect = item;
            if (item == null || item.deleted) {
                // Deleted on the phone while this was going on. The next run sees to it.
                return;
            }
            if (item.note.fresh) {
                if (!create(item)) {
                    return;
                }
                continue;
            }
            Set<String> mine = format.changes(item.synced, item.content);
            if (mine != null && mine.isEmpty() && item.note.attempts.isEmpty()
                    && !decisions.putBack.contains(item.file)) {
                // Opened and saved as it was. Fetched again, in case it isn't quite what it looks like.
                store.mark(item, item.synced, item.known, "", null);
                return;
            }
            Comparison compared = compare(item);
            if (compared.original == null) {
                if (!deletedThere(item, compared.mine, round == 0)) {
                    return;
                }
                continue;
            }
            if (compared.mine == null) {
                giveUp(item, compared, null, UPDATED);
                return;
            }
            if (compared.server == null || isConfidential(compared.original)) {
                giveUp(item, compared, compared.mine, compared.server == null ? UNWRITABLE : CONFIDENTIAL);
                return;
            }
            Set<String> unsaved = format.unsaved(compared.mine, item.content, compared.server);
            Set<String> clashes = format.clashes(unsaved, compared.theirs, item.content, compared.server);
            askAbout(item, compared.mine, clashes, compared.server);
            Set<String> details = new LinkedHashSet<>(unsaved);
            details.removeAll(clashes);

            Fingerprint phone = format.fingerprint(item.content);
            String text = compared.original.text;
            Fingerprint sent = compared.there;
            Set<String> homeless = new LinkedHashSet<>();
            if (!details.isEmpty()) {
                try {
                    text = format.merge(compared.original.text, item.content, details, now, homeless);
                    sent = format.fingerprint(format.toPhone(text));
                } catch (DavFormat.UnwritableException | ContentLines.DamagedException | RuntimeException e) {
                    giveUp(item, compared, details, UNWRITABLE);
                    return;
                }
            }
            if (text.equals(compared.original.text)) {
                // Nothing to send, but the phone may lack something the server has.
                reportHomeless(item, homeless);
                settle(item, phone, compared.known, "");
                return;
            }
            if (compared.original.tag.isEmpty() || compared.original.tag.equals(refusedTag)) {
                // It is still the version it was, so it isn't that somebody else was quicker.
                turnedDown(item, compared, details);
                return;
            }
            Set<String> placed = new LinkedHashSet<>(details);
            placed.removeAll(homeless);
            Set<String> changed = new LinkedHashSet<>(compared.there.differences(sent));
            Set<String> parts = new LinkedHashSet<>(changed);
            parts.addAll(placed);
            DavNote.Attempt attempt = DavNote.Attempt.saving(desk.keep(item.file, item.content, placed,
                    compared.original.text), compared.original.tag, parts, compared.synced.differences(phone),
                    homeless, phone, sent);
            remember(item, attempt);

            Answer answer = server.save(item.file, compared.original.tag, text);
            if (answer.outcome == Answer.DONE) {
                state.sentAt = now;
                sentFiles.put(item.file, text);
                desk.arrived(attempt.entry);
                for (String detail : changed) {
                    compared.known.set(detail, sent.part(detail));
                }
                // Otherwise it is fetched again. Some details follow others: an alarm may count from
                // the end of an event. And an occurrence may have been opened and saved as it was, so
                // that it stands on its own on the phone and nowhere else.
                reportHomeless(item, homeless);
                boolean complete = !item.tag.isEmpty() && !compared.news && details.equals(compared.mine)
                        && details.containsAll(changed) && !format.regroups(details, item.content)
                        && phone.groups().equals(sent.groups());
                settle(item, phone, compared.known, complete ? answer.tag : "");
                result.edited++;
                return;
            }
            if (answer.outcome == Answer.REFUSED) {
                turnedDown(item, compared, details);
                return;
            }
            refusedTag = compared.original.tag;
        }
        // Somebody is quicker every time. The note keeps it waiting.
        result.refused++;
    }

    /** Tells the user about changes for which there is no place in the server's text, if there are any. */
    private boolean reportHomeless(Local<C> item, Set<String> details) throws IOException {
        if (!details.isEmpty()) {
            desk.notSent(item.file, item.content, details, false, NO_OCCURRENCE);
            result.notSent++;
        }
        return !details.isEmpty();
    }

    /** Notes down what is about to be tried, so that it is known even if the answer never comes. */
    private void remember(Local<C> item, DavNote.Attempt attempt) throws IOException {
        DavNote.Attempt forgotten = item.note.add(attempt);
        store.note(item, item.note);
        if (forgotten != null && !forgotten.entry.isEmpty()) {
            desk.dropped(forgotten.entry);
        }
    }

    /** Everything that can be sent has been. */
    private void settle(Local<C> item, Fingerprint phone, Fingerprint known, String tag) throws IOException {
        store.mark(item, phone, known, tag, null);
        drop(item.note);
    }

    /** Forgets the copies made for attempts that came to nothing. Those that arrived stay. */
    private void drop(DavNote note) throws IOException {
        for (String entry : note.entries()) {
            desk.dropped(entry);
        }
    }

    private boolean isConfidential(Item original) {
        try {
            return shared && format.confidential(original.text);
        } catch (ContentLines.DamagedException e) {
            return true;
        }
    }

    /**
     * Brings the question about an item in line with what still has to be decided.
     *
     * @param mine what was edited on the phone since the last sync; editing a detail again is an
     *             answer to the question about it
     */
    private void askAbout(Local<C> item, Set<String> mine, Set<String> clashes, C server) throws IOException {
        Question<C> open = desk.question(item.file);
        if (open == null) {
            if (!clashes.isEmpty()) {
                desk.ask(item.file, item.content, clashes);
            }
            return;
        }
        Set<String> older = unanswered(format, open, item.content, mine);
        if (clashes.isEmpty() && older.size() == open.details.size()) {
            return;
        }
        // What makes no difference any more is settled as well. It's the server's version that counts:
        // after an interruption, the phone may still show the user's own. What has no place in there any
        // more is kept until that version is on the phone, because the user has to be told.
        Set<String> left = new HashSet<>(format.differing(older, open.content, server));
        left.addAll(format.missing(older, open.content, server));
        older.retainAll(left);
        Set<String> details = new LinkedHashSet<>(format.named(older, open.content, item.content));
        details.addAll(clashes);
        desk.ask(item.file, older.isEmpty() ? item.content : format.combine(item.content, open.content, older),
                details);
    }

    /** Returns true when an earlier attempt has put the item on the server, so that only the rest is left to send. */
    private boolean create(Local<C> item) throws IOException {
        String text;
        Fingerprint phone = format.fingerprint(item.content);
        Fingerprint sent;
        Set<String> homeless = new LinkedHashSet<>();
        item.note.stuck = "";
        try {
            text = format.create(item.content, uid(item), now, homeless);
            sent = format.fingerprint(format.toPhone(text));
        } catch (DavFormat.UnwritableException | ContentLines.DamagedException | RuntimeException e) {
            keepHere(item, UNWRITABLE);
            return false;
        }
        Set<String> all = new LinkedHashSet<>(phone.groups());
        all.addAll(sent.groups());
        remember(item, DavNote.Attempt.saving("", "", all, Collections.<String>emptySet(), homeless, phone, sent));
        if (server.save(item.file, "", text).outcome == Answer.DONE) {
            state.sentAt = now;
            sentFiles.put(item.file, "");
            desk.created(item.file, item.content);
            reportHomeless(item, homeless);
            // Fetched again at once: Android fills in things of its own when an app creates an item.
            store.mark(item, phone, sent, "", null);
            result.created++;
            return false;
        }
        Item original = server.original(item.file);
        if (adopt(item, original)) {
            return true;
        }
        turnedDown(item, null, null);
        if (original == null) {
            // The next try is made under another name and ID. This one may have been used before: a
            // server doesn't take an ID again that is still in its trash bin.
            item.note.attempts.clear();
            store.renew(item);
        }
        return false;
    }

    /**
     * Whether an earlier attempt has put a new item on the server: nobody else could know its name.
     * Then it isn't new any more, and only what was edited since is left to send.
     */
    private boolean adopt(Local<C> item, Item original) throws IOException {
        DavNote.Attempt attempt = null;
        if (original != null && original.damage.isEmpty()) {
            try {
                attempt = item.note.creator(format.fingerprint(format.toPhone(original.text)));
            } catch (ContentLines.DamagedException | RuntimeException ignored) {
                // Not what was sent, then.
            }
        }
        if (attempt == null) {
            return false;
        }
        sentFiles.put(item.file, "");
        desk.created(item.file, item.content);
        reportHomeless(item, attempt.homeless());
        store.mark(item, attempt.phone(format.version()), attempt.sent(format.version()), "", new DavNote());
        result.created++;
        return true;
    }

    /**
     * The ID all programs will know a new item by. An app may have given it one, for instance when
     * it comes from an invitation; but a server takes the same ID only once, so it isn't insisted on.
     */
    private String uid(Local<C> item) {
        String given = format.uid(item.content);
        return given.isEmpty() || item.note.refusals > 0 ? uidOf(item.file) : given;
    }

    /** A new file is called after its ID. */
    static String uidOf(String file) {
        int dot = file.lastIndexOf('.');
        return dot < 0 ? file : file.substring(0, dot);
    }

    /**
     * Edited here, deleted there. Returns true when the item is on the server again or is a new one
     * now, so that the edit can be sent.
     */
    private boolean deletedThere(Local<C> item, Set<String> mine, boolean firstTry) throws IOException {
        if (!decisions.putBack.contains(item.file)
                && (mine == null || format.unsaved(mine, item.content, null).isEmpty())) {
            // Nothing of the user's own would be lost, or nobody can tell. History has a copy.
            desk.removed(item.file, item.content);
            if (store.remove(item)) {
                result.removed++;
                state.problems.remove(item.file);
            }
            return false;
        }
        String uid = format.uid(item.content);
        if (server.elsewhere(item.file, uid)) {
            desk.notSent(item.file, item.content, mine, false, MOVED);
            result.notSent++;
            if (store.remove(item)) {
                state.problems.remove(item.file);
            }
            return false;
        }
        boolean guests = format.hasGuests(item.content);
        if (guests && !decisions.again.contains(item.file)) {
            // Creating it again would email everybody, right after they heard that it is off.
            desk.askAboutDeleted(item.file, item.content);
            if (store.remove(item)) {
                result.removed++;
                state.problems.remove(item.file);
            }
            return false;
        }
        // For the guests it has to be a new one: they have crossed out the old one.
        boolean back = !guests && firstTry && server.undelete(item.file, uid);
        desk.revived(item.file, item.content);
        if (!back) {
            createAgain(item);
        }
        look = true;
        return true;
    }

    private void sendDeletion(Waiting waiting, boolean approved) throws IOException {
        String refusedTag = null;
        for (int round = 0; round < ROUNDS; round++) {
            checkStopped();
            Local<C> item = store.claim(waiting);
            suspect = item;
            if (item == null || !item.deleted) {
                return;
            }
            if (item.note.fresh && item.note.attempts.isEmpty()) {
                // Made and deleted between two syncs. The server never heard of it.
                store.remove(item);
                return;
            }
            Comparison compared = item.note.fresh ? compareCreated(item) : compare(item);
            if (compared.original == null) {
                store.remove(item);
                result.deleted += item.note.fresh ? 0 : 1;
                return;
            }
            if (compared.mine == null || compared.server == null || isConfidential(compared.original)) {
                bringBack(item, compared.mine == null ? UPDATED : compared.server == null ? UNWRITABLE : CONFIDENTIAL);
                return;
            }
            Set<String> theirs = new LinkedHashSet<>();
            for (String detail : compared.theirs) {
                if (!format.minor(detail)) {
                    theirs.add(detail);
                }
            }
            if (!theirs.isEmpty()) {
                desk.returned(item.file, compared.server, theirs);
                store.restore(item);
                drop(item.note);
                return;
            }
            if (compared.original.tag.isEmpty() || compared.original.tag.equals(refusedTag)) {
                turnedDown(item, compared, null);
                return;
            }
            DavNote.Attempt attempt = DavNote.Attempt.deletion(
                    desk.keep(item.file, item.content, null, compared.original.text), compared.original.tag);
            remember(item, attempt);
            if (!approved) {
                state.deletions.add(now);
                store.saveState(state);
            }
            Answer answer = server.delete(item.file, compared.original.tag);
            if (answer.outcome == Answer.DONE) {
                state.sentAt = now;
                desk.arrived(attempt.entry);
                store.remove(item);
                state.problems.remove(item.file);
                result.deleted++;
                return;
            }
            if (answer.outcome == Answer.REFUSED) {
                turnedDown(item, compared, null);
                return;
            }
            refusedTag = compared.original.tag;
        }
        result.refused++;
    }

    /** For an item that was sent as new, without an answer, and has been deleted here since. */
    private Comparison compareCreated(Local<C> item) throws IOException {
        Comparison out = new Comparison();
        out.original = server.original(item.file);
        arrived(item.note, out.original);
        out.mine = Collections.emptySet();
        if (out.original != null && out.original.damage.isEmpty()) {
            try {
                C there = format.toPhone(out.original.text);
                DavNote.Attempt attempt = item.note.creator(format.fingerprint(there));
                if (attempt != null) {
                    out.theirs = new LinkedHashSet<>(attempt.sent(format.version())
                            .differences(format.fingerprint(there)));
                }
                out.server = there;
            } catch (ContentLines.DamagedException | RuntimeException ignored) {
                // Not what was sent, then, and nothing to be deleted.
            }
        }
        return out;
    }

    /** The server won't have a change. After a few times, its own version comes back. */
    private void turnedDown(Local<C> item, Comparison compared, Set<String> details) throws IOException {
        if (countFailure(item, false)) {
            abandon(item, compared, details);
        }
    }

    /**
     * Something broke while an item was being sent.
     *
     * @param trouble it was the server or the connection, not a clear no to this item
     */
    private void failed(Local<C> item, boolean trouble) throws IOException {
        if (!countFailure(item, trouble)) {
            return;
        }
        Comparison compared = null;
        Set<String> details = null;
        try {
            // A last look: perhaps it has arrived after all.
            if (item.deleted) {
                compared = item.note.fresh ? compareCreated(item) : compare(item);
                if (compared.original == null) {
                    store.remove(item);
                    return;
                }
            } else if (item.note.fresh) {
                if (adopt(item, server.original(item.file))) {
                    return;
                }
            } else {
                compared = compare(item);
                details = compared.mine;
                if (details != null && details.isEmpty()) {
                    settle(item, format.fingerprint(item.content), compared.known, "");
                    return;
                }
            }
        } catch (DavException | RuntimeException e) {
            // Not even that works, so nobody knows what has become of the attempts.
            arrived(item.note, null);
        }
        abandon(item, compared, details);
    }

    /** Returns whether it has happened often enough to give up. */
    private boolean countFailure(Local<C> item, boolean trouble) throws IOException {
        DavNote note = item.note;
        note.refusals++;
        if (note.since == 0 || note.since > now) {
            note.since = now;
        }
        // A server may have a bad day. Only when it takes other things meanwhile is it the item's fault.
        if (note.refusals >= REFUSAL_LIMIT
                && (!trouble || now - note.since >= DAY_MILLIS && state.sentAt > note.since)) {
            return true;
        }
        store.note(item, note);
        result.refused++;
        return false;
    }

    private void abandon(Local<C> item, Comparison compared, Set<String> details) throws IOException {
        if (item.deleted) {
            bringBack(item, REFUSED);
        } else if (item.note.fresh) {
            keepHere(item, REFUSED);
        } else {
            giveUp(item, compared, details, REFUSED);
        }
    }

    /** A deletion that isn't possible is taken back. */
    private void bringBack(Local<C> item, int why) throws IOException {
        desk.notSent(item.file, item.content, null, true, why);
        result.notSent++;
        store.restore(item);
        drop(item.note);
    }

    /** The server's version comes back, and the user's goes to History. */
    private void giveUp(Local<C> item, Comparison compared, Set<String> details, int why) throws IOException {
        desk.notSent(item.file, item.content, details, false, why);
        result.notSent++;
        Fingerprint synced;
        try {
            synced = format.fingerprint(item.content);
            Set<String> mine = readOnly ? format.changes(item.synced, item.content) : null;
            if (mine != null) {
                synced = except(staying(mine), synced, item.synced);
            }
        } catch (RuntimeException e) {
            synced = item.synced;
        }
        store.mark(item, synced, compared == null ? item.known : compared.known, "", null);
        drop(item.note);
    }

    /** A new item that can't be sent stays on the phone. */
    private void keepHere(Local<C> item, int why) throws IOException {
        DavNote note = item.note;
        if (why != READ_ONLY || !note.stuck.equals(DavNote.STUCK_READ_ONLY)) {
            // Said once where nothing can be sent anyway, however often the item is edited.
            desk.notCreated(item.file, item.content, why);
            result.notSent++;
        }
        note.stuck = why == READ_ONLY ? DavNote.STUCK_READ_ONLY : DavNote.STUCK_REFUSED;
        note.refusals = 0;
        note.since = 0;
        store.note(item, note);
    }

    /** Nothing can be sent from here: puts things back the way the server has them. */
    private void undo(Waiting waiting) throws IOException {
        Local<C> item = store.claim(waiting);
        suspect = item;
        if (item == null) {
            return;
        }
        if (item.note.fresh) {
            if (item.deleted) {
                store.remove(item);
            } else {
                keepHere(item, READ_ONLY);
            }
            return;
        }
        // Where it was still allowed a moment ago, some of it may have arrived.
        Comparison compared = item.note.attempts.isEmpty() ? null : compare(item);
        if (item.deleted) {
            if (compared != null && compared.original == null) {
                store.remove(item);
            } else {
                bringBack(item, READ_ONLY);
            }
            return;
        }
        Set<String> mine = compared == null || compared.original == null ? format.changes(item.synced, item.content)
                : compared.mine;
        if (mine == null) {
            giveUp(item, compared, null, UPDATED);
            return;
        }
        Set<String> lost = format.unsaved(mine, item.content, compared == null ? null : compared.server);
        lost.removeAll(staying(lost));
        if (!lost.isEmpty()) {
            giveUp(item, compared, lost, READ_ONLY);
            return;
        }
        // Reminders and the like. They are the user's own here and stay.
        store.mark(item, item.synced, compared == null ? item.known : compared.known, "", null);
        drop(item.note);
    }

    /** Those of the details that are the user's own where nothing can be sent. */
    private Set<String> staying(Set<String> details) {
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            if (format.staysHere(detail)) {
                out.add(detail);
            }
        }
        return out;
    }

    /** The user wants to keep what the server has lost. */
    private void putBack() throws IOException {
        // Whatever comes of it, the lists have to be compared afterwards.
        look |= !decisions.putBack.isEmpty();
        for (String file : decisions.putBack) {
            checkStopped();
            try {
                Local<C> item = readOnly ? null : store.read(file);
                if (item != null && item.touched) {
                    // Edited since then: it comes back along with the edit.
                    continue;
                }
                if (item != null && server.original(file) == null) {
                    if (server.undelete(file, format.uid(item.content))) {
                        result.restored++;
                    } else {
                        createAgain(item);
                    }
                }
            } catch (DavException e) {
                if (e.status > 0 && e.status != 429 && e.status != 503) {
                    // The server chokes on this one. The user is asked about it again, so that it can't
                    // be in the way of everything else forever.
                    result.unfinished.remove(file);
                }
                if (concernsAll(e)) {
                    throw e;
                }
                broken(e);
            } catch (RuntimeException e) {
                broken(e);
            }
            result.unfinished.remove(file);
        }
    }

    /** Makes a new item of one whose file is gone from the server. */
    private void createAgain(Local<C> item) throws IOException {
        DavNote note = item.note;
        note.fresh = true;
        note.attempts.clear();
        note.refusals = 0;
        note.since = 0;
        desk.renamed(item.file, store.renew(item));
        state.problems.remove(item.file);
    }

    /**
     * The last sync may have been cut off right after bringing something back. What is on the phone
     * again is done: if it disappears from the server once more, that is something new.
     */
    private void finishRestores() throws IOException {
        List<Restore<C>> restores = desk.restores();
        Set<String> here = restores.isEmpty() ? Collections.<String>emptySet() : store.tags().keySet();
        for (Restore<C> restore : restores) {
            if (here.contains(restore.file) || here.contains(restore.newFile)) {
                desk.restored(restore, 0);
            }
        }
    }

    /** Brings back on the server what the user has asked for in History. */
    private void restore() throws IOException {
        for (Restore<C> restore : desk.restores()) {
            checkStopped();
            int why;
            suspectRestore = restore;
            try {
                why = readOnly ? READ_ONLY : restore.failures >= REFUSAL_LIMIT && now - restore.since >= DAY_MILLIS
                        ? REFUSED : restore(restore);
            } catch (RuntimeException e) {
                result.log.add("An item can't be restored: " + e.getClass().getSimpleName());
                why = UNWRITABLE;
            }
            desk.restored(restore, why);
            look |= why == 0;
            result.restored += why == 0 ? 1 : 0;
        }
        suspectRestore = null;
    }

    private int restore(Restore<C> restore) throws IOException {
        if (server.original(restore.file) != null) {
            return 0;
        }
        try {
            String uid = format.uid(restore.text.isEmpty() ? restore.content : format.toPhone(restore.text));
            if (server.undelete(restore.file, uid)) {
                return 0;
            }
            String text = restore.text.isEmpty() ? format.create(restore.content, uidOf(restore.newFile), now,
                    new HashSet<String>())
                    : format.rename(restore.text, uidOf(restore.newFile));
            // "There is one already" means that an earlier attempt arrived.
            if (server.save(restore.newFile, "", text).outcome == Answer.REFUSED) {
                return REFUSED;
            }
            sentFiles.put(restore.newFile, "");
            desk.renamed(restore.file, restore.newFile);
            return 0;
        } catch (DavFormat.UnwritableException | ContentLines.DamagedException e) {
            return UNWRITABLE;
        }
    }

    // ------------------------------------------------------------
    //  Receiving
    // ------------------------------------------------------------

    private void receive(String token, boolean firstTime) throws IOException {
        Map<String, String> local = store.tags();
        // Whatever still waits to be sent is compared when that happens. Until then it is left alone.
        Map<String, Waiting> waiting = new HashMap<>();
        for (Waiting item : store.waiting()) {
            if (!item.file.isEmpty()) {
                waiting.put(item.file, item);
            }
        }
        boolean unknown = false;
        for (Map.Entry<String, String> entry : local.entrySet()) {
            unknown |= entry.getValue().isEmpty() && !waiting.containsKey(entry.getKey())
                    && !state.unusable.containsKey(entry.getKey());
        }
        long age = now - state.comparedAt;
        if (!look && !unknown && Collections.disjoint(decisions.remove, local.keySet()) && !token.isEmpty()
                && token.equals(state.token) && age >= 0 && age < COMPARE_AGAIN_MILLIS) {
            result.unchanged = true;
            result.unusable = state.unusable.size();
            return;
        }
        checkStopped();

        Map<String, String> remote = server.tags();
        state.unusable.keySet().retainAll(remote.keySet());
        state.ignored.keySet().retainAll(remote.keySet());
        removeGone(local, remote, waiting);

        List<String> wanted = new ArrayList<>();
        for (Map.Entry<String, String> entry : remote.entrySet()) {
            String file = entry.getKey();
            String tag = entry.getValue();
            boolean known = !tag.isEmpty() && (tag.equals(local.get(file))
                    || tag.equals(state.unusable.get(file)) || tag.equals(state.ignored.get(file)));
            if (!known && !waiting.containsKey(file)) {
                wanted.add(file);
            }
        }
        int batch = server.batchSize();
        for (int from = 0; from < wanted.size(); from += batch) {
            checkStopped();
            progress.onProgress(false, from, wanted.size());
            List<String> files = wanted.subList(from, Math.min(from + batch, wanted.size()));
            Map<String, Item> items = server.fetch(files);
            for (String file : files) {
                checkStopped();
                Item item = items.get(file);
                if (item != null) {
                    take(file, item, remote.get(file), !firstTime);
                }
            }
            // The items carry their own tags; this keeps what else was found out about them.
            store.saveState(state);
        }
        progress.onProgress(false, wanted.size(), wanted.size());

        result.unusable = state.unusable.size();
        state.token = token;
        state.comparedAt = now;
    }

    private void removeGone(Map<String, String> local, Map<String, String> remote, Map<String, Waiting> waiting)
            throws IOException {
        List<String> gone = new ArrayList<>();
        List<String> doubtful = new ArrayList<>();
        for (String file : local.keySet()) {
            if (remote.containsKey(file)) {
                continue;
            }
            Waiting item = waiting.get(file);
            if (item == null && decisions.putBack.contains(file)) {
                // The user wants to keep it, so it never goes without being asked about once more,
                // whatever has kept it from being put back.
                if (!result.unfinished.contains(file)) {
                    result.held.add(file);
                }
            } else if (item == null) {
                (decisions.remove.contains(file) ? gone : doubtful).add(file);
            } else if (item.deleted && result.heldDeletions.remove(file)) {
                // Deleted on both sides by now, so there is nothing left to ask.
                Local<C> deleted = store.claim(item);
                if (deleted != null && deleted.deleted) {
                    // An earlier edit may have arrived, although nobody knows. What it replaced is kept.
                    arrived(deleted.note, null);
                    store.remove(deleted);
                }
            }
        }
        if (doubtful.size() > GONE_LIMIT && doubtful.size() * 4 > local.size()) {
            result.held.addAll(doubtful);
        } else {
            gone.addAll(doubtful);
        }
        for (String file : gone) {
            checkStopped();
            Local<C> item = store.read(file);
            if (item == null || item.touched) {
                continue;
            }
            desk.removed(file, item.content);
            if (store.remove(item)) {
                result.removed++;
                state.problems.remove(file);
            }
        }
    }

    private void take(String file, Item item, String listedTag, boolean announce) throws IOException {
        String tag = item.tag.isEmpty() ? listedTag : item.tag;
        if (item.damage.isEmpty()) {
            settleQuestion(file, item.text);
        }
        Written<C> written = item.damage.isEmpty() ? store.write(file, tag, item.text)
                : new Written<C>(Written.UNUSABLE);
        state.unusable.remove(file);
        state.ignored.remove(file);
        state.problems.remove(file);
        switch (written.outcome) {
            case Written.NEW:
                result.added++;
                if (announce) {
                    desk.received(file, written.content, null);
                }
                break;
            case Written.CHANGED:
                result.changed++;
                if (announce && written.details != null && !written.details.isEmpty()) {
                    desk.received(file, written.content, written.details);
                }
                break;
            case Written.UNUSABLE:
                state.unusable.put(file, tag);
                return;
            case Written.IGNORED:
                state.ignored.put(file, tag);
                return;
            case Written.BUSY:
                return;
            default:
                break;
        }
        if (!written.problems.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (String problem : written.problems) {
                names.append(names.length() == 0 ? "" : ", ").append(problem);
            }
            state.problems.put(file, names.toString());
        }
        if (sentFiles.containsKey(file)) {
            desk.delivered(file, written.content, sentFiles.get(file), item.text);
        }
    }

    /**
     * Brings the question about an item in line with a new version of it. Somebody may have made the
     * same change on the server by now, or the occurrence it is about doesn't take place any more.
     */
    private void settleQuestion(String file, String text) throws IOException {
        Question<C> open = desk.question(file);
        if (open == null) {
            return;
        }
        Set<String> left = new LinkedHashSet<>(open.details);
        Set<String> missing;
        try {
            C server = format.toPhone(text);
            missing = format.missing(left, open.content, server);
            left.retainAll(format.differing(left, open.content, server));
        } catch (ContentLines.DamagedException | RuntimeException e) {
            return;
        }
        if (!missing.isEmpty()) {
            desk.notSent(file, open.content, missing, false, NO_OCCURRENCE);
            result.notSent++;
        }
        if (left.size() < open.details.size()) {
            desk.ask(file, open.content, left);
        }
    }

    private void checkStopped() throws DavException {
        if (progress.stopped()) {
            throw new DavException(DavException.TEMPORARY, "Stopped");
        }
    }
}
