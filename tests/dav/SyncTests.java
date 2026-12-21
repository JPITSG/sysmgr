package com.jpitsg.sysman;

import static com.jpitsg.sysman.DavTests.check;
import static com.jpitsg.sysman.DavTests.equal;
import static com.jpitsg.sysman.DavTests.event;
import static com.jpitsg.sysman.DavTests.mapper;
import static com.jpitsg.sysman.DavTests.random;

import android.provider.CalendarContract.Events;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Note;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The sync engine between a pretend server, a pretend phone and a pretend user. */
final class SyncTests {
    private static final long MINUTE = 60_000L;

    private SyncTests() {
    }

    static void run() throws Exception {
        notes();
        combining();
        sending();
        bothSides();
        questions();
        deletedThere();
        deletedHere();
        manyDeletions();
        manyGone();
        turnedDown();
        trouble();
        lostAnswers();
        duringSync();
        readOnly();
        confidential();
        updated();
        restoring();
        undoing();
        telling();
        sentences();
        receiving();
        strange();
        interruptions();
        games();
    }

    /** What the user reads about what couldn't be done as it was asked for. */
    private static void sentences() {
        ZoneId zone = ZoneId.of("Europe/Berlin");
        // Every reason has words of its own.
        Set<String> reasons = new HashSet<>();
        for (int why = DavSyncEngine.READ_ONLY; why <= DavSyncEngine.NO_OCCURRENCE; why++) {
            reasons.add(DavText.reason(why, true));
        }
        equal(reasons.size(), DavSyncEngine.NO_OCCURRENCE);
        equal(DavText.notSent(Collections.singleton("title@20261222T090000Z"), false, DavSyncEngine.NO_OCCURRENCE,
                true, zone), "Changed on this phone: the occurrence on " + DavText.day("20261222T090000Z", zone)
                + ". Not sent, because the event doesn't take place at that time any more. The server's version is "
                + "back");
        equal(DavText.notSent(null, true, DavSyncEngine.CONFIDENTIAL, true, zone), "Deleted on this phone, but not on "
                + "the server, because it is confidential and the server shows you only part of it. It's back here");
        equal(DavText.notCreated(DavSyncEngine.READ_ONLY, false), "Made on this phone. Not sent, because you can only "
                + "look at this address book. It stays on this phone only");
        // An event that an app moved to another calendar and that is back in its own.
        String moved = "Moved to “Work” on this phone. Not moved, because ";
        equal(DavText.notMoved("Work", DavText.MOVE_READ_ONLY), moved + "you can only look at “Work”. It's back here");
        equal(DavText.notMoved("Work", DavText.MOVE_HOME_READ_ONLY), moved + "you can only look at this calendar. "
                + "It's back here");
        equal(DavText.notMoved("Work", DavText.MOVE_OWNER), moved + "it has guests, and the two calendars belong to "
                + "different people. It's back here");
        equal(DavText.notMoved("Work", DavText.MOVE_GUESTS), moved + "the server can't move it, and making it anew "
                + "would send emails to its guests. It's back here");
        equal(DavText.notMoved("Work", DavText.MOVE_CONFIDENTIAL), moved + "it is confidential and the server shows "
                + "you only part of it. It's back here");
        equal(DavText.notMoved("Work", DavText.MOVE_OCCURRENCE), "One of its occurrences was moved to “Work” on this "
                + "phone. Only a whole event can go to another calendar, so it's back here");
    }

    // ------------------------------------------------------------ the pretend world

    /** The phone's process was killed. Nothing in the app can do anything about that. */
    private static final class Killed extends Error {
    }

    /** Counts every step either side takes, and lets something happen at one of them. */
    private static final class Steps {
        static final int KILL = 0;
        /** The connection breaks: before the server got the request, or before its answer got back. */
        static final int DROP = 1;
        static final int EVENT = 2;
        int taken;
        int at = -1;
        int mode;
        Runnable event;
        boolean happened;

        void local() {
            step(false);
        }

        void network() throws DavException {
            if (step(true)) {
                throw new DavException(DavException.TEMPORARY, "Connection failed");
            }
        }

        private boolean step(boolean network) {
            if (taken++ < at || at < 0 || happened) {
                return false;
            }
            if (mode == DROP) {
                // The first one from there on that has a connection to lose.
                happened = network;
                return network;
            }
            happened = true;
            if (mode == KILL) {
                throw new Killed();
            }
            event.run();
            return false;
        }

        void set(int mode, int at, Runnable event) {
            this.mode = mode;
            this.at = at;
            this.event = event;
            taken = 0;
            happened = false;
        }
    }

    /** Sees what the phone does to the server before it is done. */
    private interface Umpire {
        void saving(String file, String old, String text);

        void deleting(String file, String old);
    }

    private static final class FakeServer implements DavSyncEngine.Server {
        /** What no text has in it. */
        static final String NOTHING = "\0";
        /** Tag and text by file name. */
        final Map<String, String[]> items = new TreeMap<>();
        final Map<String, String[]> trash = new TreeMap<>();
        /** What the phone replaced or deleted, which has to be in History then. */
        final List<String> replaced = new ArrayList<>();
        final Set<String> damaged = new HashSet<>();
        /** Text that makes the server refuse an item or choke on it, or that says it is somewhere else now. */
        String refuses = NOTHING;
        String chokes = NOTHING;
        String moved = NOTHING;
        boolean writable = true;
        boolean trashBin = true;
        /** Whether it says which version a save has made. */
        boolean tagsSaves = true;
        boolean down;
        /** It does what it is told once more, but nobody hears about it. */
        boolean losesAnswer;
        /** It adds something of its own to whatever it stores. */
        boolean rewrites;
        final Steps steps;
        Umpire umpire;
        int version;
        int fetched;
        int saved;
        int lists;

        FakeServer(Steps steps) {
            this.steps = steps;
        }

        String token() {
            return "t" + version;
        }

        void put(String file, String text) {
            items.put(file, new String[]{"\"" + ++version + "\"", text});
        }

        /** Somebody else changes something. */
        void change(String file, String... pairs) {
            String text = items.get(file)[1];
            for (int i = 0; i < pairs.length; i += 2) {
                check(text.contains(pairs[i]), "the server's text lacks " + pairs[i] + "\n" + text);
                text = text.replace(pairs[i], pairs[i + 1]);
            }
            put(file, text);
        }

        void delete(String file) {
            version++;
            trash.put(file, items.remove(file));
        }

        String text(String file) {
            String[] item = items.get(file);
            return item == null ? null : item[1];
        }

        private void check(boolean condition, String what) {
            DavTests.check(condition, what);
        }

        private void request(String text) throws DavException {
            steps.network();
            if (down || text.contains(chokes)) {
                throw new DavException(DavException.TEMPORARY, 500, "Saving: the server answered 500");
            }
        }

        private void lost() throws DavException {
            steps.network();
            if (losesAnswer) {
                losesAnswer = false;
                throw new DavException(DavException.TEMPORARY, "Connection failed");
            }
        }

        static String uid(String text) {
            int at = text.indexOf("\r\nUID:");
            return at < 0 ? "" : text.substring(at + 6, text.indexOf("\r\n", at + 6));
        }

        @Override
        public Map<String, String> tags() throws IOException {
            request("");
            lists++;
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, String[]> item : items.entrySet()) {
                out.put(item.getKey(), item.getValue()[0]);
            }
            return out;
        }

        @Override
        public int batchSize() {
            return 3;
        }

        @Override
        public Map<String, DavSyncEngine.Item> fetch(List<String> files) throws IOException {
            request("");
            Map<String, DavSyncEngine.Item> out = new LinkedHashMap<>();
            for (String file : files) {
                fetched++;
                if (damaged.contains(file)) {
                    out.put(file, DavSyncEngine.Item.damaged("broken"));
                } else if (items.containsKey(file)) {
                    out.put(file, new DavSyncEngine.Item(items.get(file)[0], items.get(file)[1]));
                }
            }
            return out;
        }

        @Override
        public DavSyncEngine.Item original(String file) throws IOException {
            request(file);
            String[] item = items.get(file);
            return item == null ? null : new DavSyncEngine.Item(item[0], item[1]);
        }

        @Override
        public DavSyncEngine.Answer save(String file, String tag, String text) throws IOException {
            request(text);
            String[] old = items.get(file);
            if (!writable || (tag.isEmpty() ? old != null : old == null || !old[0].equals(tag))) {
                return new DavSyncEngine.Answer(DavSyncEngine.Answer.CHANGED, "");
            }
            if (text.contains(refuses) || tag.isEmpty() && (taken(items, uid(text)) || taken(trash, uid(text)))) {
                return new DavSyncEngine.Answer(DavSyncEngine.Answer.REFUSED, "");
            }
            if (umpire != null) {
                umpire.saving(file, old == null ? null : old[1], text);
            }
            if (old != null) {
                replaced.add(old[1]);
            }
            saved++;
            put(file, !rewrites ? text : text.replace("\r\nX-STORED:1", "").replaceFirst("\r\nUID:", "\r\nX-STORED:1\r\nUID:"));
            String made = items.get(file)[0];
            lost();
            return new DavSyncEngine.Answer(DavSyncEngine.Answer.DONE, tagsSaves && !rewrites ? made : "");
        }

        /** As in Nextcloud: one ID once in a calendar, its trash bin included. */
        private static boolean taken(Map<String, String[]> items, String uid) {
            for (String[] item : items.values()) {
                if (!uid.isEmpty() && uid(item[1]).equals(uid)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public DavSyncEngine.Answer delete(String file, String tag) throws IOException {
            request(items.containsKey(file) ? text(file) : "");
            String[] old = items.get(file);
            if (!writable || old == null || !old[0].equals(tag)) {
                return new DavSyncEngine.Answer(DavSyncEngine.Answer.CHANGED, "");
            }
            if (old[1].contains(refuses)) {
                return new DavSyncEngine.Answer(DavSyncEngine.Answer.REFUSED, "");
            }
            if (umpire != null) {
                umpire.deleting(file, old[1]);
            }
            replaced.add(old[1]);
            delete(file);
            lost();
            return new DavSyncEngine.Answer(DavSyncEngine.Answer.DONE, "");
        }

        @Override
        public boolean undelete(String file, String uid) throws IOException {
            request("");
            if (!trashBin || !trash.containsKey(file) || items.containsKey(file)) {
                return false;
            }
            version++;
            items.put(file, trash.remove(file));
            lost();
            return true;
        }

        @Override
        public boolean elsewhere(String file, String uid) throws IOException {
            request("");
            return file.contains(moved) || uid.contains(moved);
        }
    }

    /** What the tests need to know about events or contacts that the engine doesn't. */
    private interface Kind<C> {
        DavFormat<C> format();

        C copy(C content);

        /** What becomes of something when the phone stores it. */
        C stored(C content);

        /** What is lost as soon as an item is marked as deleted. */
        void deleted(C content);

        /** Whether something deleted before its first sync is gone at once. */
        boolean vanishes();
    }

    private static final Kind<EventMapper.Unit> EVENTS = new Kind<EventMapper.Unit>() {
        @Override
        public DavFormat<EventMapper.Unit> format() {
            return mapper();
        }

        @Override
        public EventMapper.Unit copy(EventMapper.Unit content) {
            return mapper().combine(content, content, Collections.<String>emptySet());
        }

        @Override
        public EventMapper.Unit stored(EventMapper.Unit content) {
            EventMapper.Unit out = copy(content);
            for (EventMapper.Row row : out.rows) {
                // So that what the phone has isn't quite what the server has.
                row.values.put(Events.DESCRIPTION, row.string(Events.DESCRIPTION).trim());
            }
            return out;
        }

        @Override
        public void deleted(EventMapper.Unit content) {
            content.rows.get(0).reminders.clear();
        }

        @Override
        public boolean vanishes() {
            return true;
        }
    };

    private static final Kind<ContactMapper.Contact> CONTACTS = new Kind<ContactMapper.Contact>() {
        @Override
        public DavFormat<ContactMapper.Contact> format() {
            return new ContactMapper();
        }

        @Override
        public ContactMapper.Contact copy(ContactMapper.Contact content) {
            ContactMapper.Contact out = new ContactMapper.Contact();
            for (ContactMapper.Row row : content.rows) {
                ContactMapper.Row copy = new ContactMapper.Row(row.mimeType);
                copy.values.putAll(row.values);
                out.rows.add(copy);
            }
            out.labels.addAll(content.labels);
            out.photo = content.photo;
            out.photoKey = content.photoKey;
            return out;
        }

        @Override
        public ContactMapper.Contact stored(ContactMapper.Contact content) {
            ContactMapper.Contact out = copy(content);
            out.photoKey = content.photo == null ? "" : "small " + content.photo.length;
            return out;
        }

        @Override
        public void deleted(ContactMapper.Contact content) {
        }

        @Override
        public boolean vanishes() {
            return false;
        }
    };

    private static final class Row<C> {
        long id;
        String file = "";
        String tag = "";
        String synced = "";
        String known = "";
        String note = "";
        C content;
        boolean dirty;
        boolean deleted;

        // Only for the umpire of the random test, in the words of the server's fingerprint:
        /** What the server's version said that the phone shows. */
        Fingerprint seen = new Fingerprint(0);
        /** The details edited on the phone, with what the server said about them when that happened. */
        final Map<String, String> edited = new TreeMap<>();
        /** What the phone itself has put on the server. */
        final Set<String> own = new HashSet<>();
        /** It was the user who deleted it. */
        boolean unwanted;
    }

    private static final class FakePhone<C> implements DavSyncEngine.Store<C> {
        final Kind<C> kind;
        final DavFormat<C> format;
        final Steps steps;
        final Map<Long, Row<C>> rows = new TreeMap<>();
        String state = "";
        boolean readOnly;
        long next = 1;
        int names;

        FakePhone(Kind<C> kind, Steps steps) {
            this.kind = kind;
            this.format = kind.format();
            this.steps = steps;
        }

        Row<C> row(String file) {
            for (Row<C> row : rows.values()) {
                if (row.file.equals(file)) {
                    return row;
                }
            }
            return null;
        }

        /** What the user does. */
        Row<C> add(C content) {
            Row<C> row = new Row<>();
            row.id = next++;
            row.content = content;
            row.dirty = true;
            rows.put(row.id, row);
            return row;
        }

        C edit(String file) {
            Row<C> row = row(file);
            check(row != null && !row.deleted, "nothing to edit: " + file);
            row.dirty = true;
            return row.content;
        }

        void delete(Row<C> row) {
            row.unwanted = true;
            if (row.file.isEmpty() && kind.vanishes()) {
                rows.remove(row.id);
            } else {
                row.deleted = true;
                row.dirty = true;
                kind.deleted(row.content);
            }
        }

        /** The user puts some details back the way they were in another copy. */
        void take(String file, C other, Set<String> details) {
            Row<C> row = row(file);
            row.content = format.combine(row.content, other, details);
            row.dirty = true;
        }

        // What the app does.

        @Override
        public DavSyncEngine.State state() {
            steps.local();
            return DavSyncEngine.State.read(state);
        }

        @Override
        public void saveState(DavSyncEngine.State next) {
            steps.local();
            state = next.write();
        }

        @Override
        public List<DavSyncEngine.Waiting> waiting() {
            steps.local();
            List<DavSyncEngine.Waiting> out = new ArrayList<>();
            for (Row<C> row : rows.values()) {
                if (row.dirty || row.deleted || !row.note.isEmpty() || row.file.isEmpty()) {
                    out.add(new DavSyncEngine.Waiting(row.id, row.file, row.deleted, row.dirty, DavNote.read(row.note)));
                }
            }
            return out;
        }

        @Override
        public DavSyncEngine.Local<C> claim(DavSyncEngine.Waiting item) {
            steps.local();
            Row<C> row = rows.get(item.id);
            if (row == null) {
                return null;
            }
            row.dirty = false;
            if (row.note.isEmpty()) {
                DavNote note = new DavNote();
                note.fresh = row.file.isEmpty();
                row.note = note.toString();
            }
            if (row.file.isEmpty()) {
                row.file = "new-" + ++names + ".x";
            }
            steps.local();
            return local(row);
        }

        private DavSyncEngine.Local<C> local(Row<C> row) {
            return new DavSyncEngine.Local<>(row.id, row.file, row.tag, kind.copy(row.content),
                    Fingerprint.read(row.synced), Fingerprint.read(row.known), DavNote.read(row.note), row.deleted,
                    row.dirty || row.deleted || !row.note.isEmpty());
        }

        @Override
        public DavSyncEngine.Local<C> read(String file) {
            steps.local();
            Row<C> row = row(file);
            return row == null ? null : local(row);
        }

        @Override
        public void note(DavSyncEngine.Local<C> item, DavNote note) {
            steps.local();
            if (rows.containsKey(item.id)) {
                rows.get(item.id).note = note.toString();
            }
            steps.local();
        }

        @Override
        public void mark(DavSyncEngine.Local<C> item, Fingerprint synced, Fingerprint known, String tag, DavNote note) {
            steps.local();
            Row<C> row = rows.get(item.id);
            if (row != null) {
                row.synced = synced.toString();
                row.known = known.toString();
                row.tag = tag;
                row.note = note == null ? "" : note.toString();
                if (note == null && !row.dirty) {
                    row.edited.clear();
                }
            }
            steps.local();
        }

        @Override
        public void restore(DavSyncEngine.Local<C> item) {
            steps.local();
            Row<C> row = rows.get(item.id);
            if (row != null) {
                row.deleted = false;
                row.unwanted = false;
                row.dirty = false;
                // Android has thrown the reminders away. Those that are missing aren't the user's doing.
                Fingerprint synced = Fingerprint.read(row.synced);
                for (String detail : new ArrayList<>(synced.groups())) {
                    if (format.staysHere(detail)) {
                        synced.remove(detail);
                    }
                }
                row.synced = synced.toString();
                row.note = "";
                row.tag = "";
            }
            steps.local();
        }

        @Override
        public String renew(DavSyncEngine.Local<C> item) {
            steps.local();
            Row<C> row = rows.get(item.id);
            if (row != null) {
                row.note = item.note.toString();
                row.file = "new-" + ++names + ".x";
                row.tag = "";
                if (row.content instanceof EventMapper.Unit) {
                    for (EventMapper.Row event : ((EventMapper.Unit) row.content).rows) {
                        event.values.put(Events.UID_2445, null);
                    }
                }
            }
            steps.local();
            return row == null ? item.file : row.file;
        }

        @Override
        public boolean remove(DavSyncEngine.Local<C> item) {
            steps.local();
            Row<C> row = rows.get(item.id);
            if (row != null && row.dirty) {
                return false;
            }
            rows.remove(item.id);
            steps.local();
            return true;
        }

        @Override
        public Map<String, String> tags() {
            steps.local();
            Map<String, String> out = new LinkedHashMap<>();
            for (Row<C> row : rows.values()) {
                DavNote note = DavNote.read(row.note);
                if (!row.file.isEmpty() && (note == null || !note.fresh)) {
                    out.put(row.file, row.synced.startsWith(format.version() + ";") ? row.tag : "");
                }
            }
            return out;
        }

        @Override
        public DavSyncEngine.Written<C> write(String file, String tag, String text) {
            steps.local();
            if (text.contains("X-IGNORE")) {
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.IGNORED);
            }
            C server;
            try {
                server = format.toPhone(text);
            } catch (ContentLines.DamagedException e) {
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
            }
            Row<C> row = row(file);
            if (row != null && (row.dirty || row.deleted || !row.note.isEmpty())) {
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
            }
            boolean isNew = row == null;
            if (isNew) {
                row = add(null);
                row.dirty = false;
                row.file = file;
            }
            C content = kind.stored(server);
            Set<String> details = format.changes(Fingerprint.read(row.known), server);
            Fingerprint known = format.fingerprint(server);
            // Reminders of the user's own stay.
            Set<String> mine = isNew ? Collections.<String>emptySet()
                    : format.own(Fingerprint.read(row.synced), row.content, content);
            boolean own = !mine.isEmpty();
            Set<String> named = own ? format.named(mine, row.content, content) : mine;
            content = own ? format.combine(content, row.content, mine) : content;
            Fingerprint synced = format.fingerprint(content);
            synced = own ? DavSyncEngine.except(named, synced, known) : synced;
            row.content = content;
            row.known = known.toString();
            row.synced = known.toString();
            row.tag = "";
            row.seen = known;
            row.edited.clear();
            row.own.clear();
            // Only now it can be read back, to see what Android has made of it.
            steps.local();
            if (row.dirty || row.deleted) {
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
            }
            row.synced = synced.toString();
            row.tag = tag;
            // Where they can be sent by now, they are.
            row.dirty = own && !readOnly;
            steps.local();
            return new DavSyncEngine.Written<>(isNew ? DavSyncEngine.Written.NEW
                    : details != null && details.isEmpty() ? DavSyncEngine.Written.SAME
                    : DavSyncEngine.Written.CHANGED, kind.copy(content), details,
                    text.contains("X-ODD") ? Arrays.asList("A", "B") : null);
        }
    }

    /** One line in History. */
    private static final class Entry<C> {
        String kind = "";
        String file = "";
        C content;
        Set<String> details;
        String original = "";
        boolean pending;
        /** Nothing left to bring back. */
        boolean restored;
        int why;

        boolean restorable() {
            return (kind.equals("deleted") || kind.equals("removed")) && !restored;
        }

        @Override
        public String toString() {
            return kind + (why == 0 ? "" : " " + why) + (details == null ? "" : " " + new TreeSet<>(details));
        }
    }

    private static final class FakeDesk<C> implements DavSyncEngine.Desk<C> {
        final Steps steps;
        final Map<String, Entry<C>> history = new LinkedHashMap<>();
        final Map<String, DavSyncEngine.Question<C>> questions = new TreeMap<>();
        /** Events with guests that were edited here and deleted there. */
        final Map<String, C> deleted = new TreeMap<>();
        final Map<String, DavSyncEngine.Restore<C>> restores = new LinkedHashMap<>();
        /** The server's text of what was sent, as it was read again. */
        final Map<String, String> delivered = new TreeMap<>();
        /** What the user has decided to put back on the server. */
        Set<String> wanted = Collections.emptySet();
        boolean full;
        int next;

        FakeDesk(Steps steps) {
            this.steps = steps;
        }

        private Entry<C> add(String kind, String file, C content, Collection<String> details) throws IOException {
            steps.local();
            if (full) {
                throw new IOException("No space left on device");
            }
            Entry<C> entry = new Entry<>();
            entry.kind = kind;
            entry.file = file;
            entry.content = content;
            entry.details = details == null ? null : new TreeSet<>(details);
            history.put("h" + next++, entry);
            return entry;
        }

        /** What the user sees, without the first words of each line repeating. */
        List<String> shown() {
            List<String> out = new ArrayList<>();
            for (Entry<C> entry : history.values()) {
                if (!entry.pending) {
                    out.add(entry.toString());
                }
            }
            return out;
        }

        @Override
        public String keep(String file, C content, Set<String> details, String original) throws IOException {
            Entry<C> entry = add(details == null ? "deleted" : "sent", file, content, details);
            entry.original = original;
            entry.pending = true;
            String id = "h" + (next - 1);
            steps.local();
            return id;
        }

        /** What these entries offered to bring back is there again, or a newer entry offers it. */
        private void outdated(String file, String except) {
            for (Map.Entry<String, Entry<C>> entry : history.entrySet()) {
                Entry<C> one = entry.getValue();
                if (one.file.equals(file) && one.restorable() && !one.pending && !entry.getKey().equals(except)) {
                    one.restored = true;
                }
            }
        }

        @Override
        public void arrived(String id) {
            steps.local();
            if (history.containsKey(id)) {
                history.get(id).pending = false;
                if (history.get(id).restorable()) {
                    outdated(history.get(id).file, id);
                }
            }
        }

        @Override
        public void dropped(String id) {
            steps.local();
            if (history.containsKey(id) && history.get(id).pending) {
                history.remove(id);
            }
        }

        @Override
        public void sweep(Set<String> known) {
            steps.local();
            for (String id : new ArrayList<>(history.keySet())) {
                if (history.get(id).pending && !known.contains(id)) {
                    history.remove(id);
                }
            }
        }

        @Override
        public void created(String file, C content) throws IOException {
            add("created", file, content, null);
        }

        @Override
        public void delivered(String file, C content, String sent, String text) {
            delivered.put(file, text);
        }

        @Override
        public void received(String file, C content, Collection<String> details) throws IOException {
            if (details == null) {
                outdated(file, "");
                if (deleted.containsKey(file)) {
                    add("is back", file, deleted.get(file), null);
                    deleted.remove(file);
                }
            }
            add("received", file, content, details);
        }

        @Override
        public void removed(String file, C content) throws IOException {
            check(!wanted.contains(file), "removes " + file + ", which the user wants to put back");
            outdated(file, "");
            add("removed", file, content, null);
        }

        @Override
        public void revived(String file, C content) throws IOException {
            outdated(file, "");
            add("revived", file, content, null);
            if (deleted.containsKey(file)) {
                // As the app does: the question whether to create it again is answered by now.
                add("put away", file, deleted.remove(file), null);
            }
        }

        @Override
        public void renamed(String from, String to) {
            steps.local();
            for (Entry<C> entry : history.values()) {
                entry.file = entry.file.equals(from) ? to : entry.file;
            }
            if (questions.containsKey(from)) {
                questions.put(to, questions.remove(from));
            }
        }

        @Override
        public void returned(String file, C content, Collection<String> details) throws IOException {
            add("returned", file, content, details);
        }

        @Override
        public void notSent(String file, C content, Set<String> details, boolean deletion, int why) throws IOException {
            add(deletion ? "not deleted" : "not sent", file, content, details).why = why;
        }

        @Override
        public void notCreated(String file, C content, int why) throws IOException {
            add("not created", file, content, null).why = why;
        }

        @Override
        public DavSyncEngine.Question<C> question(String file) {
            return questions.get(file);
        }

        @Override
        public void ask(String file, C content, Set<String> details) {
            steps.local();
            if (details.isEmpty()) {
                questions.remove(file);
            } else {
                questions.put(file, new DavSyncEngine.Question<>(content, new TreeSet<>(details)));
            }
            steps.local();
        }

        @Override
        public void askAboutDeleted(String file, C content) {
            steps.local();
            deleted.put(file, content);
            steps.local();
            outdated(file, "");
        }

        @Override
        public List<DavSyncEngine.Restore<C>> restores() {
            return new ArrayList<>(restores.values());
        }

        @Override
        public void restored(DavSyncEngine.Restore<C> restore, int why) throws IOException {
            steps.local();
            if (restores.remove(restore.entry) != null) {
                add("restored", restore.file, null, null).why = why;
            }
        }

        @Override
        public void restoreFailed(DavSyncEngine.Restore<C> restore) {
            restores.put(restore.entry, new DavSyncEngine.Restore<>(restore.entry, restore.file, restore.newFile,
                    restore.text, restore.content, restore.since, restore.failures + 1));
        }
    }

    private static final class World<C> implements DavSyncEngine.Progress {
        final Steps steps = new Steps();
        final FakeServer server = new FakeServer(steps);
        final FakePhone<C> phone;
        final FakeDesk<C> desk = new FakeDesk<>(steps);
        final DavFormat<C> format;
        final DavSyncEngine.Decisions decisions = new DavSyncEngine.Decisions();
        boolean readOnly;
        boolean shared;
        /** The phone can't know for certain what has arrived. Then it may keep a copy too many. */
        boolean unsure;
        long now = EventWritingTests.NOW;

        World(Kind<C> kind) {
            phone = new FakePhone<>(kind, steps);
            format = kind.format();
            desk.wanted = decisions.putBack;
        }

        DavSyncEngine.Result sync() throws IOException {
            now += MINUTE;
            phone.readOnly = readOnly;
            DavSyncEngine.Result result = new DavSyncEngine<>(server, phone, desk, format, this, readOnly, shared)
                    .run(server.token(), decisions, now);
            // As the app does once a sync is over: the user's version of something that is gone moves to History.
            for (String file : new ArrayList<>(desk.questions.keySet())) {
                if (phone.row(file) == null) {
                    DavSyncEngine.Question<C> question = desk.questions.remove(file);
                    Entry<C> entry = new Entry<>();
                    entry.kind = "put away";
                    entry.file = file;
                    entry.content = question.content;
                    entry.details = new TreeSet<>(question.details);
                    desk.history.put("h" + desk.next++, entry);
                }
            }
            return result;
        }

        /** Syncs until there is nothing left to do, and makes sure that both sides are alike then. */
        void settle(String when) throws IOException {
            DavSyncEngine.Result result = null;
            for (int i = 0; i < 5; i++) {
                result = sync();
            }
            check(result.unchanged && result.trouble == null, when + ": never comes to rest");
            same(when);
        }

        void same(String when) {
            Set<String> files = new TreeSet<>(server.items.keySet());
            for (Row<C> row : phone.rows.values()) {
                check(!row.dirty && !row.deleted && row.note.isEmpty(), when + ": still waiting: " + row.file);
                files.add(row.file);
            }
            for (String file : files) {
                Row<C> row = phone.row(file);
                String text = server.text(file);
                check(row != null && text != null, when + ": " + file + " is only on the "
                        + (row == null ? "server" : "phone") + "\n" + desk.shown());
                try {
                    C stored = phone.kind.stored(format.toPhone(text));
                    List<String> differences = format.fingerprint(stored).differences(format.fingerprint(row.content));
                    check(differences.isEmpty(), when + ": " + file + " differs in " + differences + "\n" + text);
                } catch (ContentLines.DamagedException e) {
                    throw new AssertionError(when + ": the server got something damaged\n" + text);
                }
            }
            saved(when);
        }

        /** Whatever the phone replaced or deleted on the server is in History, and nothing else pretends to be. */
        void saved(String when) {
            List<String> kept = new ArrayList<>();
            for (Entry<C> entry : desk.history.values()) {
                if (!entry.pending && !entry.original.isEmpty()) {
                    kept.add(entry.original);
                }
                check(!entry.pending, when + ": neither sent nor dropped: " + entry);
            }
            for (String text : server.replaced) {
                check(kept.remove(text), when + ": no copy of what was replaced:\n" + text + desk.history.values());
            }
            check(unsure || kept.isEmpty(), when + ": History has " + kept.size() + " copies of nothing");
        }

        String history() {
            return desk.shown().toString();
        }

        void expect(String... history) {
            equal(history(), Arrays.toString(history));
            desk.history.clear();
            server.replaced.clear();
        }

        @Override
        public void onProgress(boolean sending, int done, int total) {
            check(done <= total, "progress " + done + " of " + total);
        }

        @Override
        public boolean stopped() {
            return false;
        }
    }

    // ---- Events to play with

    private static final String DENTIST = event("DTSTAMP:20260101T000000Z", "SEQUENCE:1", "X-UNKNOWN:kept",
            "DTSTART;TZID=Europe/Vienna:20261222T150000", "DTEND;TZID=Europe/Vienna:20261222T160000", "SUMMARY:Dentist",
            "LOCATION:Main Street", "DESCRIPTION:Bring the papers ", "BEGIN:VALARM", "ACTION:DISPLAY",
            "TRIGGER:-PT30M", "END:VALARM");

    /** A number of events with IDs of their own, of which the phone knows all. */
    private static World<EventMapper.Unit> calendar(int count) throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        for (int i = 0; i < count; i++) {
            world.server.put("e" + i, named("id" + i, "Dentist"));
        }
        world.sync();
        equal(world.phone.rows.size(), count);
        equal(world.desk.history.size(), 0);
        return world;
    }

    private static String named(String uid, String title) {
        String text = DENTIST.replaceAll("\r\nUID:[^\r]*", "\r\nUID:" + uid);
        return text.replace("SUMMARY:Dentist", "SUMMARY:" + title);
    }

    private static void title(World<EventMapper.Unit> world, String file, String title) {
        world.phone.edit(file).rows.get(0).values.put(Events.TITLE, title);
    }

    private static void start(World<EventMapper.Unit> world, String file, int hours) {
        EventMapper.Row row = world.phone.edit(file).rows.get(0);
        for (String column : new String[]{Events.DTSTART, Events.DTEND}) {
            row.values.put(column, row.number(column) + hours * 3_600_000L);
        }
    }

    private static String shownTitle(World<EventMapper.Unit> world, String file) {
        return world.phone.row(file).content.rows.get(0).string(Events.TITLE);
    }

    private static EventMapper.Unit made(String title) {
        return EventWritingTests.made(Events.TITLE, title, Events.DTSTART, DavTests.at("Europe/Vienna", 2026, 12, 24, 10, 0),
                Events.DTEND, DavTests.at("Europe/Vienna", 2026, 12, 24, 11, 0), Events.EVENT_TIMEZONE, "Europe/Vienna");
    }

    private static Set<String> set(String... names) {
        return new TreeSet<>(Arrays.asList(names));
    }

    // ------------------------------------------------------------ the small parts

    private static void notes() throws Exception {
        equal(DavNote.read(null), null);
        equal(DavNote.read(""), null);
        check(!new DavNote().toString().isEmpty(), "a note that says nothing");
        DavNote note = new DavNote();
        note.fresh = true;
        note.stuck = DavNote.STUCK_REFUSED;
        note.refusals = 2;
        note.since = 5;
        Fingerprint phone = new Fingerprint(2);
        Fingerprint sent = new Fingerprint(2);
        phone.put("title", "a");
        phone.put("skip@20261224T090000Z", "");
        sent.put("title", "b");
        sent.put("skips", "c");
        phone.put("place", "here");
        phone.put("notes@20261224T090000Z", "lost");
        note.add(DavNote.Attempt.saving("one", "\"1 a\"", set("title", "skips", "skip@20261224T090000Z", "gone"),
                set("title", "place", "notes@20261224T090000Z"), set("notes@20261224T090000Z"), phone, sent));
        note.add(DavNote.Attempt.deletion("two", "\"2\""));
        DavNote read = DavNote.read(note.toString());
        equal(read.toString(), note.toString());
        check(read.fresh && read.refusals == 2 && read.since == 5 && read.attempts.get(1).deletion, read.toString());
        equal(read.entries().toString(), "[one, two]");
        equal(read.attempts.get(0).sent(2).differences(sent), Collections.emptyList());
        check(read.waitsForever(false) && read.waitsForever(true), "stuck");
        // While the version it was meant to replace is still there, it hasn't arrived.
        check(!read.attempts.get(0).mayHaveArrived("\"1 a\"") && read.attempts.get(0).mayHaveArrived("\"2\"")
                && read.attempts.get(0).mayHaveArrived(null), "an edit");
        check(!read.attempts.get(1).mayHaveArrived("\"3\"") && read.attempts.get(1).mayHaveArrived(null), "a deletion");

        // Settling: only what the server says exactly as it was sent counts as arrived.
        Fingerprint known = new Fingerprint(2);
        known.put("title", "old");
        Fingerprint synced = known.copy();
        Fingerprint there = known.copy();
        check(!read.attempts.get(0).settle(synced, known, there), "nothing has changed there");
        equal(synced.part("place"), "");
        there.put("title", "b");
        there.put("gone", "from somebody else");
        check(read.attempts.get(0).settle(synced, known, there), "the title arrived");
        equal(known.part("title"), sent.part("title"));
        equal(synced.part("title"), phone.part("title"));
        // What was different on the phone without being sent is known of now, and says nothing about the server.
        for (String detail : new String[]{"place", "notes@20261224T090000Z"}) {
            equal(synced.part(detail), phone.part(detail));
            check(!known.has(detail), "a detail that nobody has sent");
        }
        // What had no place there is told once.
        equal(read.attempts.get(0).homeless(), set("notes@20261224T090000Z"));
        equal(read.attempts.get(0).homeless(), Collections.emptySet());
        equal(DavNote.read(read.toString()).attempts.get(0).homeless(), Collections.emptySet());
        equal(read.attempts.get(0).phone(2).differences(phone), Collections.emptyList());
        // So did the rest, and what reads differently was changed since. What reads as before may not have.
        Fingerprint before = new Fingerprint(2);
        before.put("title", "old");
        before.put("place", "old");
        Fingerprint after = new Fingerprint(2);
        after.put("title", "new");
        after.put("place", "new");
        after.put("notes", "new");
        DavNote.Attempt attempt = DavNote.Attempt.saving("", "", set("title", "place", "notes"),
                Collections.<String>emptySet(), Collections.<String>emptySet(), after, after);
        for (String notes : new String[]{"", "theirs"}) {
            known = before.copy();
            synced = before.copy();
            there = after.copy();
            there.copy("place", before);
            there.remove("notes");
            if (!notes.isEmpty()) {
                there.put("notes", notes);
            }
            check(attempt.settle(synced, known, there), "the title arrived");
            equal(known.part("place"), before.part("place"));
            equal(known.part("notes"), notes.isEmpty() ? "" : after.part("notes"));
        }
        // Only so many are remembered.
        equal(note.add(DavNote.Attempt.deletion("three", "")), null);
        equal(note.add(DavNote.Attempt.deletion("four", "")).entry, "one");
        // A note that can't be read is still a note.
        check(DavNote.read("saving") != null, "a damaged note");

        DavSyncEngine.State state = new DavSyncEngine.State();
        state.token = "a\tb\n";
        state.sentAt = 7;
        state.deletions.add(1L);
        state.deletions.add(2L);
        state.unusable.put("x y", "\"1\"");
        equal(DavSyncEngine.State.read(state.write()).write(), state.write());
    }

    /** What the phone has after Undo or Use Mine was pressed. The same as before when there is nothing to do. */
    private static <C> C pressed(DavFormat<C> format, Entry<C> entry, C content) {
        try {
            C saved = entry.original.isEmpty() ? entry.content : format.toPhone(entry.original);
            // Without details it couldn't be told what was changed.
            Set<String> all = entry.details == null ? format.fingerprint(saved).groups() : entry.original.isEmpty()
                    ? entry.details : format.undoing(entry.details, saved, content);
            Set<String> wanted = format.differing(all, saved, content);
            C out = wanted.isEmpty() ? content : format.combine(content, saved, wanted);
            Set<String> left = left(format, all, saved, content, out);
            check(left.isEmpty(), "pressed " + entry + ", and it still wants " + left);
            return out;
        } catch (ContentLines.DamagedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The details that haven't come out the way they were to be taken over. An occurrence that was there
     * before keeps its name when its series goes somewhere else, until that has been sent.
     */
    private static <C> Set<String> left(DavFormat<C> format, Set<String> details, C other, C before, C after) {
        Set<String> out = new TreeSet<>();
        for (String detail : format.differing(details, other, after)) {
            if (details.contains(EventMapper.TIME) && (ambiguous(detail, (EventMapper.Unit) other,
                    (EventMapper.Unit) before, (EventMapper.Unit) after) || detail.equals(EventMapper.SKIPS)
                    && skipsRenamed((EventMapper.Unit) other, (EventMapper.Unit) before, (EventMapper.Unit) after))) {
                continue;
            }
            Set<String> one = new LinkedHashSet<>(Collections.singleton(detail));
            if (details.contains(EventMapper.TIME)) {
                one.add(EventMapper.TIME);
            }
            String name = format.named(one, other, before).iterator().next();
            if (EventMapper.occurrence(name).isEmpty() || !alike(detail, name, (EventMapper.Unit) other,
                    (EventMapper.Unit) before, (EventMapper.Unit) after)
                    && !unclear(EventMapper.occurrence(detail), (EventMapper.Unit) other, (EventMapper.Unit) before)
                    && !(EventMapper.group(detail).equals(EventMapper.SKIP) && stale(EventMapper.occurrence(detail),
                    (EventMapper.Unit) other, (EventMapper.Unit) before, (EventMapper.Unit) after))
                    && !twice(EventMapper.occurrence(detail), (EventMapper.Unit) other)) {
                out.add(detail);
            }
        }
        return out;
    }

    /**
     * Whether a name means one occurrence in one copy and another one in the other: the series was moved
     * by whole days, and both copies have something special on that day. History keeps the changes of
     * such a move by the names on both sides, so Undo can't always tell which one was meant. For the
     * dates left out, that goes for every day where they differ.
     */
    private static boolean ambiguous(String detail, EventMapper.Unit other, EventMapper.Unit before,
                                     EventMapper.Unit after) {
        if (other.row("") == null || before.row("") == null || after.row("") == null) {
            return false;
        }
        EventMapper.Moment from = EventMapper.startOf(other.row(""));
        EventMapper.Moment to = EventMapper.startOf(before.row(""));
        if (from.date != to.date || from.local.toLocalDate().equals(to.local.toLocalDate())
                || !from.local.toLocalTime().equals(to.local.toLocalTime())) {
            return false;
        }
        Set<String> days = new TreeSet<>();
        if (detail.equals(EventMapper.SKIPS)) {
            Set<String> all = special(other);
            all.addAll(special(after));
            for (String occurrence : all) {
                if (EventMapper.skipped(other, occurrence) != EventMapper.skipped(after, occurrence)) {
                    days.add(occurrence);
                }
            }
        } else {
            days.add(EventMapper.occurrence(detail));
        }
        for (String occurrence : days) {
            if (occurrence.isEmpty() || !special(other).contains(occurrence)
                    || !special(before).contains(occurrence)) {
                return false;
            }
        }
        return !days.isEmpty();
    }

    /**
     * Whether the days left out are the wanted ones once the occurrences that are still named after where
     * the series was before are put right, as the next sync does. Taking over the time of another copy
     * doesn't take them along.
     */
    private static boolean skipsRenamed(EventMapper.Unit other, EventMapper.Unit before, EventMapper.Unit after) {
        EventMapper.Row was = before.row("");
        EventMapper.Row is = after.row("");
        if (was == null || is == null || other.row("") == null) {
            return false;
        }
        EventMapper.Shift shift = new EventMapper.Shift(EventMapper.startOf(was), EventMapper.startOf(is));
        Map<String, EventMapper.Row> rows = new TreeMap<>();
        for (EventMapper.Row row : after.rows) {
            if (row.occurrence.isEmpty()) {
                continue;
            }
            String name = before.row(row.occurrence) == null ? row.occurrence
                    : EventMapper.occurrenceKey(shift.of(EventMapper.occurrenceMillis(row.occurrence)));
            if (rows.put(name, row) != null) {
                return false;
            }
        }
        Set<String> left = new TreeSet<>();
        Set<Long> unmoved = EventMapper.times(was, Events.EXDATE);
        for (Long time : EventMapper.times(is, Events.EXDATE)) {
            left.add(unmoved.contains(time) ? EventMapper.occurrenceKey(shift.of(time))
                    : EventMapper.occurrenceKey(time, is.number(Events.ALL_DAY) != 0));
        }
        Set<String> names = new TreeSet<>(rows.keySet());
        names.addAll(left);
        names.addAll(special(other));
        for (String name : names) {
            boolean skipped = rows.containsKey(name) ? rows.get(name).cancelled() : left.contains(name);
            if (skipped != EventMapper.skipped(other, name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the copy that was taken over has two rows for the same day. One of them is still named
     * after an earlier start of the series, which hadn't been sent yet, and Undo or a calendar app gave
     * the day a row of its own besides. Only one of them can be taken over.
     */
    private static boolean twice(String occurrence, EventMapper.Unit other) {
        EventMapper.Row series = other.row("");
        if (series == null || occurrence.length() < 8) {
            return false;
        }
        for (EventMapper.Row row : other.rows) {
            if (row.occurrence.length() >= 8 && !row.occurrence.equals(occurrence)
                    && row.occurrence.substring(0, 8).equals(occurrence.substring(0, 8))
                    && (!EventMapper.occurs(series, row.occurrence) || !EventMapper.occurs(series, occurrence))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the phone leaves an occurrence out once its dates are put right: it is missing where it
     * belongs, or still there where it was before the series moved, and the other copy leaves out the
     * day it goes to. A calendar app doesn't take them along when it moves a series, and neither does
     * taking over the time of another copy: that is done when the server's version is back.
     */
    private static boolean stale(String occurrence, EventMapper.Unit other, EventMapper.Unit before,
                                 EventMapper.Unit after) {
        EventMapper.Row was = before.row("");
        EventMapper.Row is = after.row("");
        if (was == null || is == null) {
            return false;
        }
        EventMapper.Shift shift = new EventMapper.Shift(EventMapper.startOf(was), EventMapper.startOf(is));
        Set<Long> unmoved = EventMapper.times(was, Events.EXDATE);
        for (Long time : EventMapper.times(is, Events.EXDATE)) {
            String moved = EventMapper.occurrenceKey(shift.of(time));
            if (moved.equals(occurrence) || unmoved.contains(time) && skips(other).contains(moved)
                    && EventMapper.occurrenceKey(time, is.number(Events.ALL_DAY) != 0).equals(occurrence)) {
                return true;
            }
        }
        return false;
    }

    /** The occurrences a copy leaves out. */
    private static Set<String> skips(EventMapper.Unit unit) {
        Set<String> out = new TreeSet<>();
        EventMapper.Row series = unit.row("");
        if (series != null) {
            for (Long time : EventMapper.times(series, Events.EXDATE)) {
                out.add(EventMapper.occurrenceKey(time, series.number(Events.ALL_DAY) != 0));
            }
        }
        for (EventMapper.Row row : unit.rows) {
            if (!row.occurrence.isEmpty() && row.cancelled()) {
                out.add(row.occurrence);
            }
        }
        return out;
    }

    /**
     * Whether two occurrences could be meant: a series that takes place every day was moved by some days,
     * and there is something special about both the one that was called so and the one that is by now,
     * and the others don't tell either.
     */
    private static boolean unclear(String occurrence, EventMapper.Unit other, EventMapper.Unit before) {
        if (other.row("") == null || before.row("") == null) {
            return false;
        }
        EventMapper.Shift shift = new EventMapper.Shift(EventMapper.startOf(other.row("")),
                EventMapper.startOf(before.row("")));
        Set<String> here = special(before);
        int same = 0;
        int moved = 0;
        for (String name : special(other)) {
            same += here.contains(name) ? 1 : 0;
            moved += here.contains(EventMapper.occurrenceKey(shift.of(EventMapper.occurrenceMillis(name)))) ? 1 : 0;
        }
        String next = EventMapper.occurrenceKey(shift.of(EventMapper.occurrenceMillis(occurrence)));
        return same == moved && !next.equals(occurrence) && here.contains(occurrence) && here.contains(next);
    }

    private static Set<String> special(EventMapper.Unit unit) {
        Set<String> out = new TreeSet<>();
        for (EventMapper.Row row : unit.rows) {
            out.add(row.occurrence);
        }
        out.remove("");
        for (Long time : EventMapper.times(unit.row(""), Events.EXDATE)) {
            out.add(EventMapper.occurrenceKey(time, unit.row("").number(Events.ALL_DAY) != 0));
        }
        return out;
    }

    /** Whether an occurrence under its old name says the same as the other copy does about it. */
    private static boolean alike(String detail, String name, EventMapper.Unit other, EventMapper.Unit before,
                                 EventMapper.Unit after) {
        EventMapper.Row row = after.row(EventMapper.occurrence(name));
        EventMapper.Row wanted = other.row(EventMapper.occurrence(detail));
        if (row != null && wanted == null && before.row("") != null) {
            // Called after the place where the series has it now, or nothing special and like the others there.
            String moved = EventMapper.occurrenceKey(new EventMapper.Shift(EventMapper.startOf(before.row("")),
                    EventMapper.startOf(after.row(""))).of(EventMapper.occurrenceMillis(row.occurrence)));
            if (other.row(moved) == null && skips(other).contains(moved)) {
                // The other copy leaves that day out, and so does the row under its old name.
                return row.cancelled();
            }
            wanted = other.row(moved) != null ? other.row(moved) : EventMapper.usual(after.row(""), moved);
        }
        String group = EventMapper.group(detail);
        return row != null && wanted != null && row.cancelled() == wanted.cancelled()
                && mapper().content(row, group).equals(mapper().content(wanted, group));
    }

    /** Going back to how something was, detail by detail. */
    private static void combining() throws Exception {
        int rounds = Integer.getInteger("rounds", 5000);
        Set<String> series = set(EventMapper.TIME, EventMapper.REPEATS, EventMapper.SKIPS);
        for (int round = 0; round < rounds; round++) {
            Random random = random(round);
            String text = EventWritingTests.text(random);
            EventMapper.Unit before = DavTests.phone(text);
            EventMapper.Unit after = EVENTS.copy(before);
            List<String> edits = new ArrayList<>();
            for (int i = 1 + random.nextInt(3); i > 0; i--) {
                edits.add(EventWritingTests.edit(after, random));
            }
            Set<String> changes = mapper().changes(mapper().fingerprint(before), after);
            EventMapper.Unit back = mapper().combine(after, before, changes);
            Set<String> left = mapper().changes(mapper().fingerprint(before), back);
            Set<String> general = EventMapper.groups(changes, "");
            for (String detail : new ArrayList<>(left)) {
                // What an occurrence has taken over from its series, when it got something of its own,
                // stays with it.
                String group = EventMapper.group(detail);
                if (!EventMapper.occurrence(detail).isEmpty() && (general.contains(group)
                        || general.contains(EventMapper.GUESTS) && (group.equals(EventMapper.ANSWERS)
                        || group.equals(EventMapper.REPLY)) || !Collections.disjoint(general, series))) {
                    left.remove(detail);
                }
            }
            check(left.isEmpty(), "round " + round + " " + edits + " still differs in " + left);
            // And nothing else has been touched.
            String first = changes.isEmpty() ? "" : changes.iterator().next();
            if (!first.isEmpty() && EventMapper.occurrence(first).isEmpty()) {
                EventMapper.Unit one = mapper().combine(after, before, Collections.singleton(first));
                Set<String> others = mapper().changes(mapper().fingerprint(after), one);
                others.remove(first);
                if (first.equals(EventMapper.GUESTS)) {
                    // Who isn't invited hasn't got an answer either.
                    others.remove(EventMapper.ANSWERS);
                    others.remove(EventMapper.REPLY);
                } else if (series.contains(first)) {
                    // When something happens, until when, and when not, only mean something together.
                    others.removeAll(series);
                }
                check(others.isEmpty(), "round " + round + ": taking " + first + " back changed " + others);
            }
        }
        // An occurrence that was cancelled comes back.
        String weekly = event("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=WEEKLY", "SUMMARY:Choir");
        EventMapper.Unit now = DavTests.phone(weekly.replace("SUMMARY", "EXDATE:20261208T090000Z,20261215T090000Z\r\nSUMMARY"));
        EventMapper.Unit back = mapper().combine(now, DavTests.phone(weekly), set("skip@20261208T090000Z"));
        equal(back.row("").string(Events.EXDATE), "20261215T090000Z");
        // So does one with details of its own, as a whole.
        EventMapper.Unit then = DavTests.phone(weekly);
        EventWritingTests.exception(then, EventMapper.occurrenceMillis("20261208T090000Z")).values.put(Events.TITLE, "Concert");
        back = mapper().combine(now, then, set("skip@20261208T090000Z", "title@20261208T090000Z"));
        equal(back.row("20261208T090000Z").string(Events.TITLE), "Concert");
        equal(back.row("").string(Events.EXDATE), "20261215T090000Z");
        // And wanting details for one means wanting it to take place, also when the server has cancelled it.
        back = mapper().combine(now, then, set("title@20261208T090000Z"));
        equal(back.row("").string(Events.EXDATE), "20261215T090000Z");
        Set<String> mine = mapper().changes(mapper().fingerprint(now), back);
        check(mine.containsAll(set("skips", "title@20261208T090000Z")), mine.toString());
        equal(mapper().clashes(mine, Collections.<String>emptySet(), back, now), Collections.<String>emptySet());
        equal(mapper().clashes(mine, set("skips"), back, now), set("skips", "title@20261208T090000Z"));
        equal(mapper().clashes(set("title@20261208T090000Z"), Collections.<String>emptySet(), then, now),
                set("title@20261208T090000Z"));
        // Taking back what was changed about a single occurrence leaves it the way the others are.
        back = mapper().combine(then, DavTests.phone(weekly), set("title@20261208T090000Z"));
        equal(back.row("20261208T090000Z").string(Events.TITLE), "Choir");
        equal(mapper().changes(mapper().fingerprint(DavTests.phone(weekly)), back), Collections.<String>emptySet());

        ContactMapper mapper = new ContactMapper();
        ContactMapper.Contact jan = DavTests.person(DavTests.APPLE_CARD);
        ContactMapper.Contact other = CONTACTS.copy(jan);
        other.name().put(StructuredName.GIVEN_NAME, "Other");
        other.rows.remove(other.rows(Phone.CONTENT_ITEM_TYPE).get(0));
        other.labels.add("New");
        other.photo = new byte[]{1};
        other.photoKey = "other";
        equal(mapper.changes(mapper.fingerprint(jan), mapper.combine(jan, other, set("phones", "photo"))), set("phones", "photo"));
        equal(mapper.changes(mapper.fingerprint(jan), mapper.combine(jan, other, set("name", "labels"))), set("name", "labels"));
    }

    // ------------------------------------------------------------ one side at a time

    private static void sending() throws Exception {
        World<EventMapper.Unit> world = calendar(3);
        int fetched = world.server.fetched;
        int lists = world.server.lists;
        title(world, "e0", "Surgery");
        DavSyncEngine.Result result = world.sync();
        equal(result.edited, 1);
        check(world.server.text("e0").contains("SUMMARY:Surgery") && world.server.text("e0").contains("X-UNKNOWN:kept"),
                world.server.text("e0"));
        equal(world.server.text("e0").replace("SUMMARY:Surgery", "SUMMARY:Dentist"), named("id0", "Dentist"));
        // Neither a list nor a download was needed, and the next look finds everything in step.
        equal(world.server.fetched, fetched);
        equal(world.server.lists, lists);
        world.settle("after an edit");
        equal(world.server.fetched, fetched);
        world.expect("sent [title]");

        // A server that doesn't say which version it has made of it.
        world.server.tagsSaves = false;
        title(world, "e1", "Surgery");
        world.sync();
        equal(world.server.fetched, fetched + 1);
        world.settle("without a tag");
        world.expect("sent [title]");
        world.server.tagsSaves = true;

        // New and deleted.
        world.phone.add(made("Party"));
        world.phone.delete(world.phone.row("e2"));
        result = world.sync();
        equal(result.created + " " + result.deleted, "1 1");
        world.settle("new and deleted");
        world.expect("deleted", "created");
        equal(world.server.items.keySet().toString(), "[e0, e1, new-1.x]");
        check(world.server.text("new-1.x").contains("UID:new-1\r\n"), world.server.text("new-1.x"));
        equal(shownTitle(world, "new-1.x"), "Party");

        // Made and deleted before it was ever sent; opened and saved without a change.
        world.phone.delete(world.phone.add(made("Never mind")));
        world.phone.edit("e0");
        int saved = world.server.saved;
        world.settle("nothing to tell");
        equal(world.server.saved, saved);
        world.expect();

        // A colour can't be sent: the server's comes back.
        world.phone.edit("e0").rows.get(0).values.put(Events.EVENT_COLOR, 5L);
        world.settle("a colour");
        equal(world.server.saved, saved);
        world.expect();

        // No room for a copy in History: nothing is sent.
        world.desk.full = true;
        title(world, "e0", "Holiday");
        try {
            world.sync();
            check(false, "sent without a copy");
        } catch (DavException e) {
            throw e;
        } catch (IOException expected) {
            equal(world.server.saved, saved);
        }
        world.desk.full = false;
        world.settle("with room again");
        check(world.server.text("e0").contains("SUMMARY:Holiday"), "sent later");

        // An ID that an app gave it and that is in use already: after a refusal it gets its own.
        EventMapper.Unit invited = made("Invited");
        invited.rows.get(0).values.put(Events.UID_2445, "id1");
        Row<EventMapper.Unit> row = world.phone.add(invited);
        equal(world.sync().refused, 1);
        world.settle("an ID of its own");
        String text = world.server.text(row.file);
        check(text.contains("UID:" + DavSyncEngine.uidOf(row.file) + "\r\n"), text);

        // A whole series with an occurrence of its own and one that is cancelled.
        EventMapper.Unit series = EventWritingTests.made(Events.TITLE, "Choir", Events.DTSTART, EventWritingTests.NOW,
                Events.DURATION, "P3600S", Events.EVENT_TIMEZONE, "UTC", Events.RRULE, "FREQ=WEEKLY");
        EventWritingTests.exception(series, EventWritingTests.NOW + 7 * 86_400_000L).values.put(Events.TITLE, "Concert");
        EventWritingTests.cancel(series, EventWritingTests.NOW + 14 * 86_400_000L);
        row = world.phone.add(series);
        world.settle("a series");
        equal(row.content.rows.size(), 2);
        EventMapper.Unit known = world.phone.edit(row.file);
        EventWritingTests.cancel(known, EventWritingTests.NOW + 21 * 86_400_000L);
        world.settle("a cancelled occurrence");
        equal(EventMapper.times(row.content.row("").string(Events.EXDATE)).size(), 2);

        // Contacts work the same.
        World<ContactMapper.Contact> people = new World<>(CONTACTS);
        people.server.put("a", DavTests.APPLE_CARD);
        people.sync();
        people.phone.edit("a").rows(Phone.CONTENT_ITEM_TYPE).get(0).put(Phone.NUMBER, "+1 555 010 0099");
        ContactMapper.Contact lee = new ContactMapper.Contact();
        lee.rows.add(new ContactMapper.Row(StructuredName.CONTENT_ITEM_TYPE).put(StructuredName.DISPLAY_NAME, "Lee"));
        lee.photo = new byte[]{1, 2, 3};
        lee.photoKey = "small 3";
        people.phone.add(lee);
        people.settle("contacts");
        check(people.server.text("a").contains("+1 555 010 0099"), people.server.text("a"));
        check(people.server.text("new-1.x").contains("PHOTO;ENCODING=b;TYPE=JPEG:AQID"), people.server.text("new-1.x"));
        people.expect("sent [phones]", "created");
    }

    private static void bothSides() throws Exception {
        World<EventMapper.Unit> world = calendar(4);
        // Different details: both stay, nobody is asked.
        title(world, "e0", "Surgery");
        world.server.change("e0", "LOCATION:Main Street", "LOCATION:Station Road");
        world.settle("different details");
        check(world.server.text("e0").contains("SUMMARY:Surgery") && world.server.text("e0").contains("Station Road"), "both");
        world.expect("sent [title]", "received [place]");
        // The same change on both sides.
        title(world, "e1", "Surgery");
        world.server.change("e1", "SUMMARY:Dentist", "SUMMARY:Surgery");
        int saved = world.server.saved;
        world.settle("the same change");
        equal(world.server.saved, saved);
        equal(world.desk.questions.size(), 0);
        world.expect("received [title]");
        // Deleted on both sides.
        world.phone.delete(world.phone.row("e2"));
        world.server.delete("e2");
        world.settle("deleted twice");
        world.expect();
        // Somebody else is quicker while this is being sent, once and every time.
        title(world, "e3", "Surgery");
        world.steps.set(Steps.EVENT, 12, new Runnable() {
            @Override
            public void run() {
                world.server.change("e3", "Main Street", "Elsewhere");
            }
        });
        world.settle("somebody was quicker");
        check(world.server.text("e3").contains("SUMMARY:Surgery") && world.server.text("e3").contains("Elsewhere"), "both");
        world.expect("sent [title]", "received [place]");
    }

    private static void questions() throws Exception {
        World<EventMapper.Unit> world = calendar(1);
        // The same detail: the server's version shows, the phone's waits. Everything else is combined.
        start(world, "e0", 1);
        title(world, "e0", "Surgery");
        world.server.change("e0", "T150000", "T170000", "T160000", "T180000");
        world.settle("a clash");
        world.expect("sent [title]", "received [time]");
        equal(world.desk.questions.get("e0").details, set("time"));
        check(world.server.text("e0").contains("T170000") && world.server.text("e0").contains("SUMMARY:Surgery"),
                world.server.text("e0"));
        equal(world.phone.row("e0").content.rows.get(0).number(Events.DTSTART),
                DavTests.at("Europe/Vienna", 2026, 12, 22, 17, 0));
        // Another detail changes: the question stays.
        world.phone.edit("e0").rows.get(0).values.put(Events.EVENT_LOCATION, "Elsewhere");
        world.settle("another detail");
        equal(world.desk.questions.get("e0").details, set("time"));
        // Keep Mine: an edit like any other.
        DavSyncEngine.Question<EventMapper.Unit> question = world.desk.questions.remove("e0");
        world.phone.take("e0", question.content, question.details);
        world.settle("keeping mine");
        check(world.server.text("e0").contains("T160000") && world.server.text("e0").contains("LOCATION:Elsewhere"),
                world.server.text("e0"));
        world.expect("sent [place]", "sent [time]");

        // A second clash about something else joins the first one.
        title(world, "e0", "Mine");
        world.server.change("e0", "SUMMARY:Surgery", "SUMMARY:Theirs");
        world.settle("a clash about the title");
        start(world, "e0", 1);
        world.server.change("e0", "T160000", "T110000", "T170000", "T120000");
        world.settle("and one about the time");
        question = world.desk.questions.get("e0");
        equal(question.details, set("time", "title"));
        equal(question.content.rows.get(0).string(Events.TITLE), "Mine");
        equal(question.content.rows.get(0).number(Events.DTSTART), DavTests.at("Europe/Vienna", 2026, 12, 22, 17, 0));
        // Edited once more: that is the answer about the title.
        title(world, "e0", "Newest");
        world.settle("answered by an edit");
        equal(world.desk.questions.get("e0").details, set("time"));
        check(world.server.text("e0").contains("SUMMARY:Newest"), world.server.text("e0"));
        // And somebody makes the same change on the server.
        world.server.change("e0", "T110000", "T170000", "T120000", "T180000");
        world.settle("answered by the server");
        equal(world.desk.questions.size(), 0);

        // A clash about one occurrence.
        world.server.put("w", event("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=WEEKLY", "SUMMARY:Choir"));
        world.settle("a series");
        world.desk.history.clear();
        world.server.replaced.clear();
        EventWritingTests.exception(world.phone.edit("w"), EventMapper.occurrenceMillis("20261222T090000Z"))
                .values.put(Events.TITLE, "Mine");
        world.server.change("w", "END:VCALENDAR", String.join("\r\n", "BEGIN:VEVENT", "UID:x",
                "RECURRENCE-ID:20261222T090000Z", "DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Theirs",
                "END:VEVENT", "END:VCALENDAR"));
        world.settle("a clash about an occurrence");
        question = world.desk.questions.remove("w");
        equal(question.details, set("title@20261222T090000Z"));
        world.phone.take("w", question.content, question.details);
        world.settle("keeping mine for the occurrence");
        check(world.server.text("w").contains("SUMMARY:Mine") && !world.server.text("w").contains("Theirs"), world.server.text("w"));

        // Killed right after asking. The phone still shows the user's own version, which is about to be
        // replaced, so there is nothing to choose between yet.
        int early = 0;
        int ready = 0;
        for (int at = 0; at < 40; at++) {
            world = calendar(1);
            title(world, "e0", "Mine");
            world.server.change("e0", "SUMMARY:Dentist", "SUMMARY:Theirs");
            world.steps.set(Steps.KILL, at, null);
            try {
                world.sync();
            } catch (Killed expected) {
                // The next sync makes up for it.
            }
            question = world.desk.questions.get("e0");
            world.steps.set(Steps.KILL, -1, null);
            if (question != null) {
                boolean theirs = shownTitle(world, "e0").equals("Theirs");
                Set<String> open = DavSyncEngine.open(world.format, question, world.phone.local(world.phone.row("e0")));
                check(theirs || open == null || open.isEmpty(), "the choice would be between mine and mine");
                early += theirs ? 0 : 1;
                ready += open == null || open.isEmpty() ? 0 : 1;
            }
            world.settle("killed at " + at);
            question = world.desk.questions.get("e0");
            equal(DavSyncEngine.open(world.format, question, world.phone.local(world.phone.row("e0"))), set("title"));
        }
        check(early > 0 && ready > 0, "never killed in between");

        World<ContactMapper.Contact> people = new World<>(CONTACTS);
        people.server.put("a", DavTests.APPLE_CARD);
        people.sync();
        people.phone.edit("a").rows(Note.CONTENT_ITEM_TYPE).get(0).put(Note.NOTE, "Mine");
        people.server.change("a", "NOTE:", "NOTE:Theirs ");
        people.settle("a clash about a contact");
        equal(people.desk.questions.get("a").details, set("notes"));
        check(people.phone.row("a").content.rows(Note.CONTENT_ITEM_TYPE).get(0).string(Note.NOTE).startsWith("Theirs"), "theirs");
    }

    // ------------------------------------------------------------ deletions

    private static void deletedThere() throws Exception {
        // Nextcloud's trash bin gives it back as it was, and the edit goes on top.
        World<EventMapper.Unit> world = calendar(2);
        title(world, "e0", "Surgery");
        world.server.delete("e0");
        world.settle("back from the trash");
        check(world.server.text("e0").contains("SUMMARY:Surgery") && world.server.text("e0").contains("X-UNKNOWN:kept"),
                world.server.text("e0"));
        world.expect("revived", "sent [title]");
        // Without one, it is created again under another name and ID.
        world.server.trashBin = false;
        title(world, "e0", "Holiday");
        world.server.delete("e0");
        world.settle("created again");
        equal(world.server.items.keySet().toString(), "[e1, new-1.x]");
        check(world.server.text("new-1.x").contains("SUMMARY:Holiday") && world.server.text("new-1.x").contains("UID:new-1\r\n"),
                world.server.text("new-1.x"));
        world.expect("revived", "created");
        // An open question goes along with it.
        title(world, "new-1.x", "Fun");
        world.server.change("new-1.x", "SUMMARY:Holiday", "SUMMARY:Journey");
        world.sync();
        equal(world.desk.questions.keySet().toString(), "[new-1.x]");
        world.phone.edit("new-1.x").rows.get(0).values.put(Events.EVENT_LOCATION, "Beach");
        world.server.delete("new-1.x");
        world.settle("created again with a question");
        equal(world.desk.questions.keySet().toString(), "[new-2.x]");
        check(world.server.text("new-2.x").contains("SUMMARY:Journey\r\n"), world.server.text("new-2.x"));
        equal(DavSyncEngine.open(mapper(), world.desk.questions.remove("new-2.x"),
                world.phone.local(world.phone.row("new-2.x"))).toString(), "[title]");
        world.desk.history.clear();
        world.server.replaced.clear();
        // Nothing was really changed, or nothing that could be sent: then the deletion counts.
        world.phone.edit("e1").rows.get(0).values.put(Events.EVENT_COLOR, 5L);
        world.server.delete("e1");
        world.settle("only a colour");
        world.expect("removed");
        equal(world.server.items.size(), 1);
        // Moved to another calendar.
        title(world, "new-2.x", "Moved");
        world.server.moved = "new-2";
        world.server.delete("new-2.x");
        world.settle("moved away");
        world.expect("not sent 5 [title]");
        equal(world.phone.rows.size(), 0);

        // With guests it stays deleted, and the user decides.
        world = new World<>(EVENTS);
        world.server.put("m", event("DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Meeting",
                "ORGANIZER:mailto:owner@example.com", "ATTENDEE;PARTSTAT=ACCEPTED:mailto:kim@example.com"));
        world.sync();
        title(world, "m", "Meeting 2");
        world.server.delete("m");
        world.settle("with guests");
        world.expect();
        equal(world.phone.rows.size() + world.server.items.size(), 0);
        equal(shown(world.desk.deleted.get("m")), "Meeting 2");
        // Create Again is a new event made of what was kept.
        EventMapper.Unit kept = world.desk.deleted.remove("m");
        kept.rows.get(0).values.put(Events.UID_2445, null);
        world.phone.add(kept);
        world.settle("created again");
        check(world.server.text("new-1.x").contains("mailto:kim@example.com"), world.server.text("new-1.x"));
        // Merely moved to another calendar: there is nothing to ask.
        world.desk.history.clear();
        title(world, "new-1.x", "Meeting 3");
        world.server.moved = "new-1";
        world.server.delete("new-1.x");
        world.settle("moved away with its guests");
        world.expect("not sent 5 [title]");
        check(world.desk.deleted.isEmpty(), "asked about something that isn't deleted");

        // Somebody else brings it back while the question is open.
        world = new World<>(EVENTS);
        world.server.put("m", event("DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Meeting",
                "ORGANIZER:mailto:owner@example.com", "ATTENDEE;PARTSTAT=ACCEPTED:mailto:kim@example.com"));
        world.sync();
        title(world, "m", "Meeting 2");
        world.server.delete("m");
        world.sync();
        world.server.undelete("m", "");
        world.settle("back by itself");
        world.expect("is back", "received");
        check(world.desk.deleted.isEmpty(), "still asking");

        // Edited once more while the question is being asked: it stays on the phone, and Create Again
        // means that one. It mustn't become two.
        for (int at = 0; at < 25; at++) {
            final World<EventMapper.Unit> late = new World<>(EVENTS);
            late.server.put("m", event("DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Meeting",
                    "ORGANIZER:mailto:owner@example.com", "ATTENDEE;PARTSTAT=ACCEPTED:mailto:kim@example.com"));
            late.sync();
            title(late, "m", "Meeting 2");
            late.server.delete("m");
            late.steps.set(Steps.EVENT, at, new Runnable() {
                @Override
                public void run() {
                    if (late.phone.row("m") != null) {
                        late.phone.edit("m").rows.get(0).values.put(Events.DESCRIPTION, "Bring the plans");
                    }
                }
            });
            late.sync();
            late.steps.set(Steps.KILL, -1, null);
            check(late.desk.deleted.containsKey("m"), "not asked, " + at);
            EventMapper.Unit mine = late.desk.deleted.remove("m");
            if (late.phone.row("m") == null) {
                mine.rows.get(0).values.put(Events.UID_2445, null);
                late.phone.add(mine);
            } else {
                late.decisions.again.add("m");
            }
            late.sync();
            late.decisions.again.clear();
            late.settle("created again, edited at " + at);
            equal(late.server.items.size(), 1);
            check(late.desk.deleted.isEmpty(), "asked twice, " + at);
            check(late.server.text("new-1.x").contains("SUMMARY:Meeting 2"), late.server.text("new-1.x"));
        }
    }

    private static String shown(EventMapper.Unit unit) {
        return unit.rows.get(0).string(Events.TITLE);
    }

    private static void deletedHere() throws Exception {
        World<EventMapper.Unit> world = calendar(3);
        // Changed on the server since: it comes back.
        world.phone.delete(world.phone.row("e0"));
        world.server.change("e0", "SUMMARY:Dentist", "SUMMARY:Surgery");
        world.settle("changed there");
        equal(shownTitle(world, "e0"), "Surgery");
        equal(world.phone.row("e0").content.rows.get(0).reminders.size(), 1);
        world.expect("returned [title]", "received [title]");
        // Deleted on both, changed and then deleted here.
        title(world, "e1", "Surgery");
        world.phone.delete(world.phone.row("e1"));
        world.settle("changed and deleted");
        equal(world.server.items.keySet().toString(), "[e0, e2]");
        world.expect("deleted");
        check(world.server.trash.get("e1")[1].contains("SUMMARY:Dentist"), "the last change isn't worth sending");
        // Only a guest has answered: that is no reason to keep it.
        world.server.put("m", event("DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Meeting",
                "ORGANIZER:mailto:owner@example.com", "ATTENDEE;PARTSTAT=NEEDS-ACTION:mailto:kim@example.com"));
        world.settle("an invitation");
        world.phone.delete(world.phone.row("m"));
        world.server.change("m", "NEEDS-ACTION", "ACCEPTED");
        world.settle("an answer");
        check(!world.server.items.containsKey("m"), "kept for an answer");
    }

    private static void manyDeletions() throws Exception {
        World<EventMapper.Unit> world = calendar(40);
        for (int i = 0; i < 10; i++) {
            world.phone.delete(world.phone.row("e" + i));
        }
        DavSyncEngine.Result result = world.sync();
        equal(result.deleted, 10);
        equal(result.heldDeletions.size(), 0);
        // One more on the same day is one too many, with something else that isn't held up by it.
        world.phone.delete(world.phone.row("e10"));
        title(world, "e11", "Surgery");
        result = world.sync();
        equal(result.deleted, 0);
        equal(result.edited, 1);
        equal(result.heldDeletions.toString(), "[e10]");
        check(world.server.items.containsKey("e10"), "deleted without asking");
        // Once asked, it isn't done behind the user's back later on.
        world.decisions.asked.add("e10");
        world.now += 2 * DavSyncEngine.DAY_MILLIS;
        equal(world.sync().heldDeletions.toString(), "[e10]");
        // A new one that day is fine by itself.
        world.phone.delete(world.phone.row("e12"));
        result = world.sync();
        equal(result.heldDeletions + " " + result.deleted, "[e10] 1");
        // Deleted on the server as well meanwhile: nothing left to ask.
        world.server.delete("e10");
        result = world.sync();
        equal(result.heldDeletions.size(), 0);
        world.decisions.asked.clear();
        world.settle("no question left");

        // Twenty at once: all of them wait, and then all of them go, without counting for later ones.
        for (int i = 15; i < 35; i++) {
            world.phone.delete(world.phone.row("e" + i));
        }
        // What was never sent is nothing to ask about.
        world.phone.delete(world.phone.add(made("Never")));
        result = world.sync();
        equal(result.heldDeletions.size(), 20);
        equal(result.deleted, 0);
        world.decisions.delete.addAll(result.heldDeletions);
        // The connection breaks after some of them. The answer still goes for the others.
        world.steps.set(Steps.DROP, 30, null);
        result = world.sync();
        int deleted = result.deleted;
        check(result.trouble != null && deleted > 0 && deleted < 19, "not cut off in between: " + deleted);
        equal(result.heldDeletions.size(), 0);
        equal(result.unfinished.size(), 20 - deleted);
        world.steps.set(Steps.KILL, -1, null);
        world.decisions.delete.retainAll(result.unfinished);
        result = world.sync();
        equal(result.deleted + " " + result.unfinished, 20 - deleted + " []");
        world.decisions.delete.clear();
        world.phone.delete(world.phone.row("e14"));
        equal(world.sync().deleted, 1);
        world.settle("twenty fewer");

        // One was deleted there without an answer, and one saved, before the others made it too many.
        world = calendar(20);
        world.server.change("e1", "SUMMARY:Dentist", "SUMMARY:Surgery");
        world.settle("a title of its own");
        for (String file : new String[]{"e0", "e1"}) {
            if (file.equals("e0")) {
                world.phone.delete(world.phone.row(file));
            } else {
                title(world, file, "Operation");
            }
            world.server.losesAnswer = true;
            check(world.sync().trouble != null, "an answer");
        }
        for (int i = 1; i < 13; i++) {
            world.phone.delete(world.phone.row("e" + i));
        }
        world.server.delete("e1");
        result = world.sync();
        equal(result.heldDeletions.size(), 11);
        equal(world.phone.rows.size(), 18);
        world.decisions.delete.addAll(result.heldDeletions);
        world.sync();
        world.decisions.delete.clear();
        world.settle("copies of everything");
        check(world.desk.history.values().toString().contains("deleted"), world.desk.history.values().toString());

        // Or they come back.
        world = calendar(12);
        for (int i = 0; i < 11; i++) {
            world.phone.delete(world.phone.row("e" + i));
        }
        equal(world.sync().heldDeletions.size(), 11);
        for (Row<EventMapper.Unit> row : world.phone.rows.values()) {
            if (row.deleted) {
                DavSyncEngine.bringBack(world.phone, world.desk, world.phone.local(row));
            }
        }
        world.settle("brought back");
        equal(world.server.items.size(), 12);
        equal(world.phone.row("e3").content.rows.get(0).reminders.size(), 1);
    }

    private static void manyGone() throws Exception {
        World<EventMapper.Unit> world = calendar(30);
        for (int i = 10; i < 30; i++) {
            world.server.delete("e" + i);
        }
        DavSyncEngine.Result result = world.sync();
        equal(result.removed, 0);
        equal(result.held.size(), 20);
        int lists = world.server.lists;
        check(world.sync().unchanged, "asked the server again");
        equal(world.server.lists, lists);
        // Two are put back, from the trash and without one; the rest may go.
        world.decisions.remove.addAll(result.held);
        world.decisions.remove.removeAll(set("e10", "e11"));
        world.decisions.putBack.add("e10");
        world.decisions.putBack.add("e11");
        world.server.trash.remove("e11");
        result = world.sync();
        equal(result.removed, 18);
        world.decisions.remove.clear();
        world.decisions.putBack.clear();
        world.settle("put back");
        equal(world.server.items.size(), 12);
        check(world.server.items.containsKey("e10") && !world.server.items.containsKey("e11"), "names");
        // However often it is cut off: the answer goes until all of them are back, and none is lost,
        // nor there twice.
        for (int fault = 0; fault < 2; fault++) {
            for (int at = 0; ; at++) {
                world = calendar(16);
                world.server.trashBin = at % 2 == 0;
                for (int i = 0; i < 12; i++) {
                    world.server.delete("e" + i);
                }
                result = world.sync();
                equal(result.held.size(), 12);
                world.phone.edit("e3");
                title(world, "e4", "Surgery");
                world.decisions.putBack.addAll(result.held);
                world.steps.set(fault == 0 ? Steps.KILL : Steps.DROP, at, null);
                boolean cut = false;
                for (int round = 0; round < 3; round++) {
                    try {
                        result = world.sync();
                        check(result.held.isEmpty(), "asked again, " + at);
                        world.decisions.putBack.retainAll(result.unfinished);
                        cut |= result.trouble != null;
                        check(result.trouble != null || result.unfinished.isEmpty(), "left undone, " + at);
                    } catch (Killed | DavException e) {
                        cut = true;
                    }
                    world.steps.set(Steps.KILL, -1, null);
                }
                check(world.decisions.putBack.isEmpty(), "never done, " + at);
                world.settle("put back, cut off at " + at);
                equal(world.server.items.size(), 16);
                if (!cut) {
                    check(at > 30, "only " + at + " steps");
                    break;
                }
            }
        }
        // A server that chokes on one of them isn't asked about it over and over.
        world = calendar(16);
        for (int i = 0; i < 12; i++) {
            world.server.delete("e" + i);
        }
        world.decisions.putBack.addAll(world.sync().held);
        world.server.chokes = "e5";
        result = world.sync();
        check(result.trouble != null && result.removed == 0, "removed one");
        equal(result.held.toString(), "[e5]");
        check(!result.unfinished.contains("e5"), "goes on with it");
        world.server.chokes = FakeServer.NOTHING;
        world.decisions.putBack.retainAll(result.unfinished);
        world.decisions.putBack.addAll(result.held);
        equal(world.sync().unfinished.size(), 0);
        world.decisions.putBack.clear();
        world.settle("in spite of the choking");
        equal(world.server.items.size(), 16);
        // Where nothing may be put back any more, that is asked about, too.
        world = calendar(16);
        for (int i = 0; i < 12; i++) {
            world.server.delete("e" + i);
        }
        world.decisions.putBack.addAll(world.sync().held);
        world.readOnly = true;
        result = world.sync();
        equal(result.held.size() + " " + result.removed + " " + result.unfinished, "12 0 []");
        // Ten may go, and so may more when they are a small part.
        world = calendar(60);
        for (int i = 0; i < 14; i++) {
            world.server.delete("e" + i);
        }
        equal(world.sync().removed, 14);
    }

    // ------------------------------------------------------------ a server that says no

    private static void turnedDown() throws Exception {
        // Access taken away: the server acts as if the event weren't there.
        World<EventMapper.Unit> world = calendar(3);
        world.server.writable = false;
        title(world, "e0", "Surgery");
        world.phone.delete(world.phone.row("e1"));
        equal(world.sync().refused, 2);
        equal(world.sync().refused, 2);
        equal(shownTitle(world, "e0"), "Surgery");
        DavSyncEngine.Result result = world.sync();
        equal(result.notSent, 2);
        world.settle("taken back");
        equal(shownTitle(world, "e0"), "Dentist");
        equal(world.server.saved, 0);
        world.expect("not deleted 2", "not sent 2 [title]");
        world.server.writable = true;

        // Something the server doesn't take. A new event stays on the phone, and is tried again when it changes.
        world.server.refuses = "BAD";
        title(world, "e0", "BAD");
        Row<EventMapper.Unit> party = world.phone.add(made("BAD"));
        for (int i = 0; i < 3; i++) {
            result = world.sync();
        }
        equal(result.notSent, 2);
        equal(world.sync().notSent + world.sync().refused, 0);
        check(world.sync().unchanged, "never comes to rest");
        world.expect("not sent 2 [title]", "not created 2");
        equal(shownTitle(world, "e0"), "Dentist");
        check(world.phone.rows.containsKey(party.id), "the new event is gone");
        party.content.rows.get(0).values.put(Events.TITLE, "Good");
        party.dirty = true;
        world.settle("a better title");
        world.expect("created");
        // Deleting one that was refused.
        party = world.phone.add(made("BAD"));
        for (int i = 0; i < 3; i++) {
            world.sync();
        }
        world.phone.delete(party);
        world.settle("deleted again");
        equal(world.server.items.size(), 4);

        // Something that can't be written without damaging the rest.
        world.server.put("odd", named("odd", "Odd").replace("SUMMARY:Odd", "SUMMARY:Odd\r\nCLASS:PUBLIC"));
        world.settle("another");
        world.desk.history.clear();
        world.phone.edit("odd");
        world.server.items.get("odd")[1] = "nonsense";
        title(world, "odd", "x");
        world.server.items.get("odd")[0] = "\"changed\"";
        equal(world.sync().notSent, 1);
        world.expect("not sent 3 [title]");
        int lists = world.server.lists;
        world.sync();
        check(world.sync().unchanged && world.server.lists <= lists + 1, "looks at the damaged one forever");
    }

    private static void trouble() throws Exception {
        // One event the server chokes on: everything else goes through.
        World<EventMapper.Unit> world = calendar(3);
        world.server.chokes = "POISON";
        title(world, "e0", "POISON");
        world.server.change("e2", "Main Street", "Elsewhere");
        DavSyncEngine.Result result = world.sync();
        check(result.trouble != null, "no trouble reported");
        equal(result.changed, 1);
        for (int i = 0; i < 4; i++) {
            world.now += DavSyncEngine.DAY_MILLIS;
            // For as long as the server has taken nothing else since, it may be its own fault.
            result = world.sync();
            check(result.trouble != null && result.notSent == 0, "gave up too soon");
        }
        title(world, "e1", "Surgery");
        result = world.sync();
        check(world.server.text("e1").contains("Surgery"), "held up by another event");
        equal(result.edited + " " + result.notSent, "1 1");
        world.settle("gave up on it");
        equal(shownTitle(world, "e0"), "Dentist");
        check(world.history().contains("not sent 2 [title]"), world.history());

        // The server is down: nothing is given up, however long it takes.
        world = calendar(1);
        title(world, "e0", "Surgery");
        world.server.down = true;
        for (int i = 0; i < 10; i++) {
            world.now += DavSyncEngine.DAY_MILLIS;
            try {
                result = world.sync();
                check(result.trouble != null && result.notSent == 0, "no trouble");
            } catch (DavException expected) {
                // After a week it asks for the list, too, and doesn't get it.
                equal(expected.kind, DavException.TEMPORARY);
            }
        }
        world.server.down = false;
        world.settle("up again");
        world.expect("sent [title]");
    }

    /** The server got it, but nobody knows. */
    private static void lostAnswers() throws Exception {
        for (int again = 0; again < 5; again++) {
            World<EventMapper.Unit> world = calendar(2);
            title(world, "e0", "Surgery");
            lose(world);
            check(world.server.text("e0").contains("SUMMARY:Surgery"), "it did arrive");
            if (again == 1) {
                // Edited once more before the next sync: no clash with oneself.
                title(world, "e0", "Holiday");
            } else if (again == 2) {
                // And even back to what it was.
                title(world, "e0", "Dentist");
            } else if (again == 3) {
                world.server.change("e0", "Main Street", "Elsewhere");
                title(world, "e0", "Holiday");
            } else if (again == 4) {
                world.phone.delete(world.phone.row("e0"));
            }
            world.settle("lost answer " + again);
            equal(world.desk.questions.size(), 0);
            if (again < 4) {
                check(world.server.text("e0").contains("SUMMARY:" + (again == 0 ? "Surgery" : again == 2 ? "Dentist" : "Holiday")),
                        world.server.text("e0"));
            }
            equal(world.server.items.size(), again == 4 ? 1 : 2);
        }
        // A new event: however it goes on, there is one of it.
        for (int again = 0; again < 4; again++) {
            World<EventMapper.Unit> world = calendar(1);
            Row<EventMapper.Unit> party = world.phone.add(made("Party"));
            lose(world);
            equal(world.server.items.size(), 2);
            if (again == 1) {
                party.content.rows.get(0).values.put(Events.TITLE, "Big party");
                party.dirty = true;
            } else if (again == 2) {
                world.phone.delete(party);
            } else if (again == 3) {
                world.server.change(party.file, "SUMMARY:Party", "SUMMARY:Their party");
                party.content.rows.get(0).values.put(Events.EVENT_LOCATION, "Here");
                party.dirty = true;
            }
            world.settle("new, lost answer " + again);
            equal(world.server.items.size(), again == 2 ? 1 : 2);
            equal(world.desk.questions.size(), 0);
            if (again == 1) {
                check(world.server.text(party.file).contains("SUMMARY:Big party"), world.server.text(party.file));
            } else if (again == 3) {
                check(world.server.text(party.file).contains("SUMMARY:Their party")
                        && world.server.text(party.file).contains("LOCATION:Here"), world.server.text(party.file));
            }
        }
        // A deletion.
        World<EventMapper.Unit> world = calendar(2);
        world.phone.delete(world.phone.row("e0"));
        lose(world);
        world.settle("deletion, lost answer");
        world.expect("deleted");
        // An occurrence gets a title of its own, and its series becomes an all-day one, by which the server
        // gives the occurrence another name. What is typed into it before that is known here isn't lost.
        world = choir();
        EventMapper.Unit choir = world.phone.edit("w");
        EventWritingTests.exception(choir, EventMapper.occurrenceMillis("20261222T090000Z")).values.put(Events.TITLE, "Concert");
        EventMapper.Row series = choir.row("");
        series.values.put(Events.ALL_DAY, 1L);
        series.values.put(Events.EVENT_TIMEZONE, "UTC");
        series.values.put(Events.DTSTART, DavTests.at("UTC", 2026, 12, 1, 0, 0));
        series.values.put(Events.DURATION, "P1D");
        lose(world);
        check(world.server.text("w").contains("RECURRENCE-ID;VALUE=DATE:20261222"), world.server.text("w"));
        world.phone.edit("w").row("20261222T090000Z").values.put(Events.DESCRIPTION, "In the old hall");
        world.settle("typed into an occurrence after a lost answer");
        equal(world.history(), "[sent [time, title@20261222T090000Z], not sent 7 [notes@20261222T090000Z]]");
        equal(world.desk.questions.size(), 0);
        equal(world.phone.row("w").content.row("20261222").string(Events.TITLE), "Concert");
        // The same when it is an hour later, where the old name would pass for one more occurrence.
        world = choir();
        choir = world.phone.edit("w");
        EventWritingTests.exception(choir, EventMapper.occurrenceMillis("20261222T090000Z")).values.put(Events.TITLE, "Concert");
        choir.row("").values.put(Events.DTSTART, EventMapper.occurrenceMillis("20261201T100000Z"));
        lose(world);
        check(world.server.text("w").contains("RECURRENCE-ID:20261222T100000Z"), world.server.text("w"));
        world.phone.edit("w").row("20261222T090000Z").values.put(Events.DESCRIPTION, "In the old hall");
        world.settle("typed into an occurrence after a lost answer");
        check(!world.server.text("w").contains("T090000Z"), world.server.text("w"));
        world.desk.history.remove("h0");
        equal(world.history(), "[not sent 7 [notes@20261222T090000Z]]");
        equal(world.phone.row("w").content.row("20261222T100000Z").string(Events.TITLE), "Concert");
        // Nor does it get lost without a word when that answer isn't heard, either.
        for (int lost = 0; lost < 2; lost++) {
            world = choir();
            choir = world.phone.edit("w");
            choir.row("").values.put(Events.TITLE, "Singing");
            EventWritingTests.exception(choir, EventMapper.occurrenceMillis("20261222T100000Z")).values.put(Events.TITLE, "Concert");
            if (lost == 1) {
                lose(world);
            }
            world.settle("an occurrence that isn't one");
            check(!world.server.text("w").contains("Concert"), world.server.text("w"));
            world.expect("sent [title]", "not sent 7 [title@20261222T100000Z]");
            // As a new event.
            choir = EventWritingTests.made(Events.TITLE, "Choir", Events.DTSTART, EventMapper.occurrenceMillis("20261201T090000Z"),
                    Events.DURATION, "P3600S", Events.EVENT_TIMEZONE, "UTC", Events.RRULE, "FREQ=WEEKLY");
            EventWritingTests.exception(choir, EventMapper.occurrenceMillis("20261223T090000Z")).values.put(Events.TITLE, "Concert");
            world.phone.add(choir);
            if (lost == 1) {
                lose(world);
            }
            world.settle("a new series with an occurrence that isn't one");
            check(!world.server.text("new-1.x").contains("Concert"), world.server.text("new-1.x"));
            world.expect("created", "not sent 7 [title@20261223T090000Z]");
        }
    }

    /** A series on the server and on the phone. */
    private static World<EventMapper.Unit> choir() throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        world.server.put("w", event("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=WEEKLY",
                "SUMMARY:Choir"));
        world.sync();
        return world;
    }

    /** Syncs, and loses the answer to the first thing that changes something on the server. */
    private static void lose(World<?> world) throws IOException {
        world.server.losesAnswer = true;
        DavSyncEngine.Result result = null;
        try {
            result = world.sync();
        } catch (DavException expected) {
            // Nothing else worked either, then.
        }
        check(!world.server.losesAnswer, "nothing was sent");
        check(result == null || result.trouble != null, "the answer wasn't lost");
    }

    // ------------------------------------------------------------ edits at the wrong moment

    /** At whatever moment the user does something, nothing of it gets lost. */
    private static void duringSync() throws Exception {
        for (int what = 0; what < 6; what++) {
            int at = 0;
            for (boolean happened = true; happened; at++) {
                final World<EventMapper.Unit> world = calendar(3);
                final int action = what;
                title(world, "e0", "First");
                final Row<EventMapper.Unit> party = world.phone.add(made("Party"));
                world.server.change("e1", "Main Street", "Elsewhere");
                world.steps.set(Steps.EVENT, at, new Runnable() {
                    @Override
                    public void run() {
                        if (action == 0) {
                            title(world, "e0", "Second");
                        } else if (action == 1) {
                            title(world, "e1", "Mine");
                        } else if (action == 2) {
                            world.phone.delete(world.phone.row("e0"));
                        } else if (action == 3) {
                            party.content.rows.get(0).values.put(Events.TITLE, "Big party");
                            party.dirty = true;
                        } else if (action == 4) {
                            world.phone.delete(party);
                        } else {
                            world.phone.delete(world.phone.row("e1"));
                        }
                    }
                });
                String when = "action " + what + " at step " + at;
                world.sync();
                happened = world.steps.happened;
                world.steps.set(Steps.EVENT, -1, null);
                if (!happened) {
                    world.steps.event = null;
                }
                world.settle(when);
                equal(world.desk.questions.size(), 0);
                if (!happened) {
                    continue;
                }
                String first = world.server.text("e0");
                String second = world.server.text("e1");
                String third = world.server.text(party.file);
                check(what == 2 ? first == null : first.contains(what == 0 ? "SUMMARY:Second" : "SUMMARY:First"), when);
                if (what == 5) {
                    // Deleted before or after the phone heard that somebody had changed it.
                    check(second == null || world.history().contains("returned [place]"), when + world.history());
                } else {
                    check(second.contains(what == 1 ? "SUMMARY:Mine" : "SUMMARY:Dentist") && second.contains("Elsewhere"), when);
                }
                check(what == 4 ? third == null : third.contains(what == 3 ? "SUMMARY:Big party" : "SUMMARY:Party"), when);
                equal(world.server.items.size(), 4 - (what == 2 || what == 4 || second == null ? 1 : 0));
            }
            check(at > 20, "too few steps: " + at);
        }
    }

    // ------------------------------------------------------------ places and items that can't be changed

    private static void readOnly() throws Exception {
        World<EventMapper.Unit> world = calendar(4);
        world.readOnly = true;
        title(world, "e0", "Mine");
        world.phone.delete(world.phone.row("e1"));
        world.phone.edit("e2").rows.get(0).reminders.clear();
        world.phone.edit("e2").rows.get(0).reminders.add(new EventMapper.Reminder(5, 1));
        Row<EventMapper.Unit> party = world.phone.add(made("Party"));
        DavSyncEngine.Result result = world.sync();
        equal(result.notSent, 3);
        equal(world.history(), "[not deleted 1, not sent 1 [title], not created 1]");
        equal(world.server.saved + world.server.replaced.size(), 0);
        equal(shownTitle(world, "e0"), "Dentist");
        equal(world.phone.row("e1").content.rows.get(0).reminders.size(), 1);
        equal(world.phone.row("e2").content.rows.get(0).reminders.toString(),
                Arrays.asList(new EventMapper.Reminder(5, 1)).toString());
        check(world.phone.rows.containsKey(party.id), "the new event is gone");
        world.sync();
        check(world.sync().unchanged, "never comes to rest");
        world.desk.history.clear();
        // It isn't said again when the event that stays here is edited.
        party.content.rows.get(0).values.put(Events.TITLE, "Big party");
        party.dirty = true;
        world.sync();
        equal(world.desk.history.size(), 0);
        // Reminders of one's own stay when the owner changes something, even the reminder.
        world.server.change("e2", "SUMMARY:Dentist", "SUMMARY:Surgery", "-PT30M", "-PT45M");
        world.sync();
        equal(shownTitle(world, "e2"), "Surgery");
        equal(world.phone.row("e2").content.rows.get(0).reminders.get(0).minutes, 5);
        // Deleting what was never sent.
        Row<EventMapper.Unit> other = world.phone.add(made("Other"));
        world.sync();
        world.phone.delete(other);
        world.sync();
        check(!world.phone.rows.containsKey(other.id), "still there");
        // Nobody wants to hear about many deletions where none of them counts.
        for (int i = 0; i < 4; i++) {
            world.phone.delete(world.phone.row("e" + i));
        }
        equal(world.sync().heldDeletions.size(), 0);
        world.sync();
        equal(world.phone.rows.size(), 5);
        // An event that comes back has the reminders of the server: Android has thrown away one's own.
        equal(world.phone.row("e2").content.rows.get(0).reminders.get(0).minutes, 45);
        world.phone.edit("e2").rows.get(0).reminders.clear();
        world.phone.edit("e2").rows.get(0).reminders.add(new EventMapper.Reminder(5, 1));
        world.sync();
        equal(world.phone.row("e2").content.rows.get(0).reminders.get(0).minutes, 5);
        // The owner allows changes: now the new event goes out.
        world.readOnly = false;
        equal(world.sync().created, 1);
        check(world.server.text(party.file).contains("SUMMARY:Big party"), world.server.text(party.file));
        // Reminders of one's own go out, too, as soon as the event is received again.
        check(world.server.text("e2").contains("-PT45M"), world.server.text("e2"));
        world.server.change("e2", "SUMMARY:Surgery", "SUMMARY:Dentist");
        world.settle("allowed from now on");
        check(world.server.text("e2").contains("TRIGGER:-PT5M") && !world.server.text("e2").contains("-PT45M"),
                world.server.text("e2"));

        // A reminder of one's own for a single occurrence goes when the owner takes the occurrence out of
        // the series. It mustn't bring it back, whatever else is changed afterwards.
        world = choir();
        world.server.change("w", "END:VCALENDAR", String.join("\r\n", "BEGIN:VEVENT", "UID:x",
                "RECURRENCE-ID:20261222T090000Z", "DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Concert",
                "END:VEVENT", "END:VCALENDAR"));
        world.readOnly = true;
        world.sync();
        world.phone.edit("w").row("20261222T090000Z").reminders.add(new EventMapper.Reminder(5, 1));
        world.sync();
        equal(world.phone.row("w").content.row("20261222T090000Z").reminders.size(), 1);
        String text = world.server.text("w");
        world.server.put("w", text.substring(0, text.lastIndexOf("BEGIN:VEVENT")).replace("RRULE",
                "EXDATE:20261222T090000Z\r\nRRULE") + "END:VCALENDAR\r\n");
        world.sync();
        equal(world.phone.row("w").content.row("20261222T090000Z"), null);
        world.readOnly = false;
        world.settle("an occurrence the owner has cancelled");
        check(world.server.text("w").contains("EXDATE:20261222T090000Z"), world.server.text("w"));
        world.expect("received [title@20261222T090000Z]", "received [own@20261222T090000Z, skips]");

        // The change arrived, the answer got lost, and then it became read only.
        for (int what = 0; what < 2; what++) {
            world = calendar(2);
            if (what == 0) {
                title(world, "e0", "Surgery");
            } else {
                world.phone.delete(world.phone.row("e0"));
            }
            lose(world);
            world.readOnly = true;
            for (int i = 0; i < 3; i++) {
                world.sync();
            }
            world.same("read only after a lost answer");
            equal(world.server.items.size(), 2 - what);
            check(!world.history().contains("not "), world.history());
        }
    }

    private static void confidential() throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        world.shared = true;
        world.server.put("c", named("c", "Busy").replace("SUMMARY:Busy", "SUMMARY:Busy\r\nCLASS:CONFIDENTIAL"));
        world.sync();
        title(world, "c", "Mine");
        equal(world.sync().notSent, 1);
        equal(shownTitle(world, "c"), "Busy");
        world.phone.delete(world.phone.row("c"));
        equal(world.sync().notSent, 1);
        world.settle("confidential");
        equal(world.server.saved + world.server.replaced.size(), 0);
        world.expect("not sent 4 [title]", "not deleted 4");
        // In a calendar of one's own, they are events like any other.
        world.shared = false;
        title(world, "c", "Mine");
        world.settle("my own");
        world.expect("sent [title]");
    }

    /** A new version of the app reads events differently than the last one did. */
    private static void updated() throws Exception {
        World<EventMapper.Unit> world = calendar(5);
        title(world, "e0", "Mine");
        world.phone.delete(world.phone.row("e1"));
        world.server.delete("e2");
        title(world, "e2", "Mine, too");
        world.server.change("e3", "SUMMARY:Dentist", "SUMMARY:Theirs");
        for (Row<EventMapper.Unit> row : world.phone.rows.values()) {
            row.synced = row.synced.replace("2;", "1;");
            row.known = row.known.replace("2;", "1;");
        }
        int fetched = world.server.fetched;
        world.settle("after an update");
        equal(world.server.saved + world.server.replaced.size(), 0);
        equal(world.server.fetched - fetched, 4);
        // Nobody can tell any more what was changed, so it is kept and the server's comes back.
        world.expect("not deleted 6", "not sent 6", "removed");
        equal(shownTitle(world, "e0"), "Dentist");
        equal(shownTitle(world, "e3"), "Theirs");
    }

    // ------------------------------------------------------------ back from History

    private static DavSyncEngine.Restore<EventMapper.Unit> restore(World<EventMapper.Unit> world, String id) {
        Entry<EventMapper.Unit> entry = world.desk.history.get(id);
        DavSyncEngine.Restore<EventMapper.Unit> restore = new DavSyncEngine.Restore<>(id, entry.file, "back.x",
                entry.original, entry.content, world.now, 0);
        world.desk.restores.put(id, restore);
        return restore;
    }

    private static void restoring() throws Exception {
        for (int way = 0; way < 4; way++) {
            World<EventMapper.Unit> world = calendar(2);
            world.phone.delete(world.phone.row("e0"));
            world.settle("deleted");
            equal(world.server.items.size(), 1);
            world.server.trashBin = way == 0;
            DavSyncEngine.Restore<EventMapper.Unit> restore = restore(world, "h0");
            if (way == 2) {
                // The answer gets lost, so that it is tried twice.
                lose(world);
                equal(world.desk.restores.size(), 1);
            } else if (way == 3) {
                world.desk.restores.put("h0", new DavSyncEngine.Restore<>("h0", "e0", "back.x", "", restore.content,
                        world.now, 0));
            }
            world.settle("restored");
            equal(world.server.items.size(), 2);
            String text = world.server.text(way == 0 ? "e0" : "back.x");
            if (way == 3) {
                // Only the phone's copy was left.
                check(text.contains("SUMMARY:Dentist") && text.contains("UID:back\r\n"), text);
            } else {
                equal(text, way == 0 ? named("id0", "Dentist") : named("back", "Dentist"));
            }
            check(world.history().startsWith("[deleted, ") && world.history().contains("restored"), world.history());
        }
        // Cut off at any moment, and before the next sync it is edited here and deleted there. It was
        // restored once, so it isn't brought back behind the question whether it should be.
        for (int at = 0; at < 60; at++) {
            for (int way = 0; way < 2; way++) {
                World<EventMapper.Unit> world = new World<>(EVENTS);
                world.server.trashBin = way == 0;
                world.server.put("m", event("DTSTART:20261222T090000Z", "DTEND:20261222T100000Z", "SUMMARY:Meeting",
                        "ORGANIZER:mailto:owner@example.com", "ATTENDEE;PARTSTAT=ACCEPTED:mailto:kim@example.com"));
                world.sync();
                world.phone.delete(world.phone.row("m"));
                world.settle("deleted");
                restore(world, "h0");
                world.steps.set(Steps.KILL, at, null);
                try {
                    world.sync();
                } catch (Killed expected) {
                    // It starts all over.
                }
                world.steps.set(Steps.KILL, -1, null);
                for (Row<EventMapper.Unit> row : world.phone.rows.values()) {
                    title(world, row.file, "Meeting 2");
                }
                for (String file : new ArrayList<>(world.server.items.keySet())) {
                    world.server.delete(file);
                }
                for (int i = 0; i < 3; i++) {
                    world.sync();
                }
                for (EventMapper.Unit mine : world.desk.deleted.values()) {
                    mine.rows.get(0).values.put(Events.UID_2445, null);
                    world.phone.add(mine);
                }
                world.settle("restored, cut off at " + at);
                check(world.server.items.size() <= 1, "restored twice, cut off at " + at);
                equal(world.desk.restores.size(), 0);
            }
        }
        // Refused, not possible, and too much for the server.
        World<EventMapper.Unit> world = calendar(1);
        world.phone.delete(world.phone.row("e0"));
        world.sync();
        world.server.trashBin = false;
        world.server.refuses = "Dentist";
        restore(world, "h0");
        world.sync();
        check(world.history().endsWith("restored 2]"), world.history());
        world.desk.history.get("h0").original = "nonsense";
        restore(world, "h0");
        world.sync();
        check(world.history().endsWith("restored 3]"), world.history());
        world.desk.history.get("h0").original = named("id0", "POISON");
        world.server.chokes = "POISON";
        restore(world, "h0");
        for (int i = 0; i < 4; i++) {
            check(world.sync().trouble != null, "no trouble");
        }
        world.now += DavSyncEngine.DAY_MILLIS;
        check(world.sync().trouble == null, "tried forever");
        check(world.history().endsWith("restored 2]"), world.history());
        // It must not keep anything else from being sent.
        world.server.put("e5", named("id5", "Dentist"));
        restore(world, "h0");
        world.sync();
        title(world, "e5", "Holiday");
        world.server.refuses = FakeServer.NOTHING;
        world.sync();
        check(world.server.text("e5").contains("Holiday"), "held up by a restore");
        world.readOnly = true;
        world.sync();
        check(world.history().endsWith("restored 1]"), world.history());
    }

    // ------------------------------------------------------------ Undo and Use Mine

    /** One event or series on both sides. */
    private static World<EventMapper.Unit> holding(String text) throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        world.server.put("w", text);
        world.sync();
        return world;
    }

    /** The server's text without what is different each time it is saved. */
    private static String text(World<EventMapper.Unit> world) {
        return world.server.text("w").replaceAll("(?m)^(SEQUENCE|DTSTAMP|LAST-MODIFIED)[^\n]*\n", "");
    }

    /** The user presses Undo or Use Mine at the newest entry in History that reads like this. */
    private static Set<String> press(World<EventMapper.Unit> world, String entry) throws Exception {
        Entry<EventMapper.Unit> found = null;
        for (Entry<EventMapper.Unit> one : world.desk.history.values()) {
            found = one.toString().equals(entry) ? one : found;
        }
        check(found != null, "no " + entry + " in " + world.history());
        Row<EventMapper.Unit> row = world.phone.row(found.file);
        EventMapper.Unit before = row.content;
        row.content = pressed(world.format, found, before);
        row.dirty = true;
        world.settle("after taking back " + entry);
        return world.format.changes(world.format.fingerprint(before), world.phone.row(found.file).content);
    }

    /** The user presses Keep Mine. */
    private static void keepMine(World<EventMapper.Unit> world) throws Exception {
        DavSyncEngine.Question<EventMapper.Unit> question = world.desk.questions.remove("w");
        Row<EventMapper.Unit> row = world.phone.row("w");
        Set<String> wanted = world.format.differing(question.details, question.content, row.content);
        check(!wanted.isEmpty(), "nothing to keep");
        world.phone.take("w", question.content, wanted);
        world.settle("keeping mine");
    }

    /** Moves the event or series the way a calendar app does, which leaves the occurrences alone. */
    private static void move(EventMapper.Unit unit, long minutes) {
        EventMapper.Row row = unit.row("");
        row.values.put(Events.DTSTART, row.number(Events.DTSTART) + minutes * MINUTE);
        if (row.string(Events.DURATION).isEmpty()) {
            row.values.put(Events.DTEND, row.number(Events.DTEND) + minutes * MINUTE);
        }
    }

    private static EventMapper.Row occurrence(EventMapper.Unit unit, String occurrence, String title) {
        EventMapper.Row row = EventWritingTests.exception(unit, EventMapper.occurrenceMillis(occurrence));
        row.values.put(Events.TITLE, title);
        return row;
    }

    private static final String CHOIR = event("DTSTAMP:20260101T000000Z", "DTSTART;TZID=Europe/Vienna:20261201T100000",
            "DTEND;TZID=Europe/Vienna:20261201T110000", "RRULE:FREQ=WEEKLY", "SUMMARY:Choir", "X-UNKNOWN:kept");
    /** The same with an occurrence that takes place somewhere else. */
    private static final String CONCERT = CHOIR.replace("END:VCALENDAR\r\n", "") + String.join("\r\n",
            "BEGIN:VEVENT", "UID:x", "RECURRENCE-ID;TZID=Europe/Vienna:20261222T100000", "X-UNKNOWN:kept, too",
            "DTSTART;TZID=Europe/Vienna:20261222T193000", "DTEND;TZID=Europe/Vienna:20261222T220000",
            "SUMMARY:Concert", "LOCATION:Town hall", "END:VEVENT", "END:VCALENDAR", "");

    /** What was sent and is then taken back leaves the server's copy the way it was, whatever it was. */
    private static void undoing() throws Exception {
        String day = "20261222T090000Z";
        // An occurrence is cancelled.
        World<EventMapper.Unit> world = holding(CHOIR);
        EventWritingTests.cancel(world.phone.edit("w"), EventMapper.occurrenceMillis(day));
        world.settle("an occurrence cancelled");
        check(text(world).contains("EXDATE;TZID=Europe/Vienna:20261222T100000\r\n"), text(world));
        press(world, "sent [skip@" + day + "]");
        equal(world.server.text("w").replaceAll("(?m)^(SEQUENCE|LAST-MODIFIED)[^\n]*\n", "")
                .replaceAll("DTSTAMP:[^\r]*", "DTSTAMP:20260101T000000Z"), CHOIR);
        // And that is taken back, too.
        press(world, "sent [skips]");
        check(text(world).contains("EXDATE;TZID=Europe/Vienna:20261222T100000\r\n"), text(world));

        // It gets a title of its own.
        world = holding(CHOIR);
        String before = text(world);
        occurrence(world.phone.edit("w"), day, "Concert");
        world.settle("an occurrence renamed");
        check(text(world).contains("SUMMARY:Concert"), text(world));
        press(world, "sent [title@" + day + "]");
        equal(text(world), before);

        // One that had details of its own is cancelled. Everything comes back, also what only the server knows.
        world = holding(CONCERT);
        before = text(world);
        world.phone.edit("w").row(day).values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
        world.settle("a special occurrence cancelled");
        check(!text(world).contains("Concert") && text(world).contains("EXDATE"), text(world));
        press(world, "sent [skip@" + day + "]");
        check(text(world).contains("SUMMARY:Concert") && text(world).contains("LOCATION:Town hall")
                && text(world).contains("T193000") && !text(world).contains("EXDATE"), text(world));
        equal(world.phone.row("w").content.rows.size(), 2);

        // The series is moved, with an occurrence that has details of its own.
        world = holding(CONCERT);
        move(world.phone.edit("w"), 60);
        world.settle("moved");
        check(text(world).contains("DTSTART;TZID=Europe/Vienna:20261201T110000")
                && text(world).contains("RECURRENCE-ID;TZID=Europe/Vienna:20261222T110000"), text(world));
        press(world, "sent [time]");
        equal(text(world), before);

        // It ends before that occurrence, which is gone with it.
        world = holding(CONCERT);
        world.phone.edit("w").row("").values.put(Events.RRULE, "FREQ=WEEKLY;UNTIL=20261215T225959Z");
        world.settle("ended");
        check(!text(world).contains("Concert"), text(world));
        equal(world.phone.row("w").content.rows.size(), 1);
        check(press(world, "sent [repeats]").contains("title@" + day), "the occurrence isn't back");
        check(text(world).contains("SUMMARY:Concert") && text(world).contains("LOCATION:Town hall")
                && text(world).contains("RRULE:FREQ=WEEKLY\r\n"), text(world));

        // It takes place only once from now on, and goes on after all.
        world = holding(CONCERT);
        EventMapper.Row row = world.phone.edit("w").row("");
        row.values.put(Events.RRULE, null);
        row.values.put(Events.DURATION, null);
        row.values.put(Events.DTEND, row.number(Events.DTSTART) + 60 * MINUTE);
        world.settle("once");
        check(!text(world).contains("RRULE") && !text(world).contains("Concert"), text(world));
        press(world, "sent [repeats]");
        check(text(world).contains("RRULE:FREQ=WEEKLY\r\n") && text(world).contains("SUMMARY:Concert"), text(world));

        // Somebody else has moved the series by then.
        world = holding(CHOIR);
        EventWritingTests.cancel(world.phone.edit("w"), EventMapper.occurrenceMillis(day));
        world.settle("an occurrence cancelled");
        world.server.change("w", "20261201T100000", "20261201T120000", "20261201T110000", "20261201T130000",
                "EXDATE;TZID=Europe/Vienna:20261222T100000", "EXDATE;TZID=Europe/Vienna:20261222T120000");
        world.settle("moved there");
        press(world, "sent [skip@" + day + "]");
        check(text(world).contains("DTSTART;TZID=Europe/Vienna:20261201T120000")
                && !text(world).contains("EXDATE"), text(world));

        // Keep Mine for an occurrence of a series that was moved at the same time.
        world = holding(CHOIR);
        occurrence(world.phone.edit("w"), day, "Mine");
        world.server.change("w", "20261201T100000", "20261201T120000", "20261201T110000", "20261201T130000");
        world.settle("moved there, renamed here");
        equal(world.desk.questions.get("w").details, set("title@" + day));
        keepMine(world);
        equal(text(world).split("RECURRENCE-ID", -1).length, 2);
        check(text(world).contains("RECURRENCE-ID;TZID=Europe/Vienna:20261222T120000\r\n")
                && text(world).contains("SUMMARY:Mine"), text(world));
        equal(world.desk.questions.size(), 0);

        // Notes of the series, and an occurrence that went when the series was shortened by somebody else.
        world = holding(CHOIR);
        EventMapper.Unit unit = world.phone.edit("w");
        occurrence(unit, day, "Choir").values.put(Events.DESCRIPTION, "Bring a cake");
        unit.row("").values.put(Events.DESCRIPTION, "Bring a cake");
        world.settle("the same notes twice");
        world.server.change("w", "RRULE:FREQ=WEEKLY", "RRULE:FREQ=WEEKLY;UNTIL=20261215T225959Z");
        String text = world.server.text("w");
        if (text.contains("RECURRENCE-ID")) {
            world.server.put("w", text.substring(0, text.lastIndexOf("BEGIN:VEVENT")) + "END:VCALENDAR\r\n");
        }
        world.settle("shortened there");
        press(world, world.desk.shown().get(0));
        check(!text(world).contains("cake") && !text(world).contains("RECURRENCE-ID"), text(world));

        // "Every Tuesday" doesn't go with a series that has begun on a Wednesday since.
        world = holding(CHOIR.replace("FREQ=WEEKLY", "FREQ=WEEKLY;BYDAY=TU"));
        world.phone.edit("w").row("").values.put(Events.RRULE, "FREQ=WEEKLY;BYDAY=TU,TH");
        world.settle("twice a week");
        row = world.phone.edit("w").row("");
        row.values.put(Events.RRULE, "FREQ=WEEKLY;BYDAY=WE,TH");
        move(world.phone.row("w").content, 24 * 60);
        world.settle("another day");
        press(world, "sent [repeats]");
        check(text(world).contains("RRULE:FREQ=WEEKLY;BYDAY=TU\r\n") && text(world).contains("20261201T100000"), text(world));

        // Left-out dates mean nothing to an event that takes place once. Nothing is wanted from them then.
        world = holding(CHOIR);
        world.server.change("w", "X-UNKNOWN", "EXDATE;TZID=Europe/Vienna:20261222T100000\r\nX-UNKNOWN");
        world.settle("cancelled there");
        row = world.phone.edit("w").row("");
        row.values.put(Events.RRULE, null);
        row.values.put(Events.DURATION, null);
        row.values.put(Events.DTEND, row.number(Events.DTSTART) + 60 * MINUTE);
        row.values.put(Events.TITLE, "Once");
        world.settle("once");
        EventMapper.Unit other = world.format.toPhone(CHOIR.replace("X-UNKNOWN",
                "EXDATE;TZID=Europe/Vienna:20261208T100000\r\nX-UNKNOWN"));
        equal(world.format.differing(set("skips", "title"), other, world.phone.row("w").content), set("title"));
        equal(world.format.missing(set("skips", "title"), other, world.phone.row("w").content), set("skips"));

        // The occurrence is cancelled, and then the series takes place all day.
        world = holding(CHOIR);
        EventWritingTests.cancel(world.phone.edit("w"), EventMapper.occurrenceMillis(day));
        world.settle("an occurrence cancelled");
        unit = world.phone.edit("w");
        row = unit.row("");
        row.values.put(Events.DTSTART, EventMapper.occurrenceMillis("20261201"));
        row.values.put(Events.ALL_DAY, 1L);
        row.values.put(Events.EVENT_TIMEZONE, "UTC");
        row.values.put(Events.DURATION, "P1D");
        world.settle("all day");
        press(world, "sent [time]");
        check(text(world).contains("DTSTART;TZID=Europe/Vienna:20261201T100000")
                && text(world).contains("EXDATE;TZID=Europe/Vienna:20261222T100000"), text(world));
    }

    /** Which occurrence is meant when the series isn't where it was. */
    private static void telling() throws Exception {
        // Every day is moved by one day, so each of these goes by the name the next one had.
        String daily = CHOIR.replace("FREQ=WEEKLY", "FREQ=DAILY;COUNT=20");
        World<EventMapper.Unit> world = holding(daily);
        EventMapper.Unit unit = world.phone.edit("w");
        occurrence(unit, "20261204T090000Z", "First");
        occurrence(unit, "20261205T090000Z", "Second");
        world.settle("two special ones");
        for (String occurrence : new String[]{"20261204T090000Z", "20261205T090000Z"}) {
            world.phone.edit("w").row(occurrence).values.put(Events.EVENT_LOCATION, "At " + occurrence.substring(6, 8));
        }
        world.settle("with places");
        world.server.put("w", world.server.text("w").replace("20261205T1", "20261206T1").replace("20261204T1", "20261205T1")
                .replace("20261201T1", "20261202T1"));
        world.settle("a day later");
        equal(world.phone.row("w").content.row("20261205T090000Z").string(Events.TITLE), "First");
        press(world, "sent [place@20261204T090000Z, place@20261205T090000Z]");
        check(!text(world).contains("LOCATION"), text(world));
        equal(world.phone.row("w").content.row("20261205T090000Z").string(Events.TITLE), "First");
        equal(world.phone.row("w").content.row("20261206T090000Z").string(Events.TITLE), "Second");
        equal(world.phone.row("w").content.rows.size(), 3);

        // A date the series leaves out takes place nevertheless when it has got details of its own. Some
        // programs write it like that.
        world = holding(CONCERT.replaceFirst("X-UNKNOWN", "EXDATE;TZID=Europe/Vienna:20261222T100000\r\nX-UNKNOWN"));
        check(!world.phone.row("w").content.row("20261222T090000Z").cancelled(), "left out");
        EventMapper.Unit plain = world.format.toPhone(CONCERT);
        equal(world.format.differing(set("skips"), plain, world.phone.row("w").content), Collections.<String>emptySet());
        equal(world.format.differing(set("skips"), world.phone.row("w").content, plain), Collections.<String>emptySet());
        // Leaving it out again takes these with it.
        world = holding(CHOIR.replace("X-UNKNOWN", "EXDATE;TZID=Europe/Vienna:20261222T100000\r\nX-UNKNOWN"));
        world.phone.edit("w").row("").values.put(Events.EXDATE, null);
        world.settle("not left out any more");
        check(!text(world).contains("EXDATE"), text(world));
        occurrence(world.phone.edit("w"), "20261222T090000Z", "Concert");
        world.settle("and special");
        check(text(world).contains("SUMMARY:Concert"), text(world));
        press(world, "sent [skips]");
        check(text(world).contains("EXDATE;TZID=Europe/Vienna:20261222T100000") && !text(world).contains("Concert"),
                text(world));
        equal(world.phone.row("w").content.rows.size(), 1);
        // And that can be taken back, too.
        press(world, world.desk.shown().get(world.desk.shown().size() - 1));
        check(!text(world).contains("EXDATE") && text(world).contains("SUMMARY:Concert"), text(world));

        // An occurrence opened and saved as it was, while the series was changed: the phone ends up with what
        // the server has, where it is like the others.
        world = holding(CHOIR);
        occurrence(world.phone.edit("w"), "20261222T090000Z", "Choir");
        world.phone.edit("w").row("").values.put(Events.DESCRIPTION, "Bring a cake");
        world.phone.edit("w").row("20261222T090000Z").values.put(Events.DESCRIPTION, "Bring a cake");
        world.settle("an occurrence opened and saved as it was");
        equal(world.phone.row("w").content.rows.size(), 1);

        // Dates alone, which get a rule: the start is among Android's dates, and there is nothing special about it.
        world = holding(CHOIR.replace("RRULE:FREQ=WEEKLY", "RDATE;TZID=Europe/Vienna:20261203T100000,20261210T100000"));
        world.phone.edit("w").row("").values.put(Events.RRULE, "FREQ=MONTHLY");
        world.settle("a rule for a list of dates");
        check(text(world).contains("RDATE;TZID=Europe/Vienna:20261203T100000,20261210T100000\r\n")
                && text(world).contains("RRULE:FREQ=MONTHLY\r\n"), text(world));
    }

    // ------------------------------------------------------------ receiving

    private static void receiving() throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        for (int i = 0; i < 40; i++) {
            world.server.put("e" + i, named("id" + i, "Dentist"));
        }
        world.server.put("odd", named("odd", "Odd").replace("SUMMARY:Odd", "SUMMARY:Odd\r\nX-ODD:1"));
        world.server.put("group", "X-IGNORE");
        world.server.put("broken", "x");
        world.server.put("damaged", "x");
        world.server.damaged.add("damaged");
        DavSyncEngine.Result result = world.sync();
        equal(result.added, 41);
        equal(result.unusable, 2);
        equal(world.desk.history.size(), 0);
        equal(DavSyncEngine.State.read(world.phone.state).problems.toString(), "{odd=A, B}");

        // Nothing new: nothing is asked, and unusable items aren't fetched again.
        int fetched = world.server.fetched;
        int lists = world.server.lists;
        check(world.sync().unchanged, "compared for nothing");
        equal(world.server.lists, lists);
        world.now += DavSyncEngine.COMPARE_AGAIN_MILLIS;
        check(!world.sync().unchanged, "not compared after a week");
        equal(world.server.fetched, fetched);
        world.now -= 2 * DavSyncEngine.COMPARE_AGAIN_MILLIS;
        check(!world.sync().unchanged, "trusted a comparison from the future");

        // A change, a new one, a deletion.
        world.server.change("e1", "SUMMARY:Dentist", "SUMMARY:Surgery");
        world.server.put("new", named("new", "New"));
        world.server.delete("e2");
        result = world.sync();
        equal(result.added + " " + result.changed + " " + result.removed, "1 1 1");
        world.expect("removed", "received [title]", "received");

        // Changed in something this app doesn't show: fetched, but not worth a word.
        world.server.change("e3", "X-UNKNOWN:kept", "X-UNKNOWN:new");
        result = world.sync();
        equal(result.changed, 0);
        world.expect();

        // No room for a copy in History: the event stays, and the next run tries again.
        world.server.delete("e9");
        world.desk.full = true;
        try {
            world.sync();
            check(false, "removed without a copy");
        } catch (IOException expected) {
            check(world.phone.row("e9") != null, "removed without a copy");
        }
        world.desk.full = false;
        equal(world.sync().removed, 1);

        // A first download carries on where it stopped.
        world = new World<>(EVENTS);
        for (int i = 0; i < 30; i++) {
            world.server.put("e" + i, named("id" + i, "Dentist"));
        }
        world.steps.set(Steps.KILL, 60, null);
        try {
            world.sync();
            check(false, "not cut off");
        } catch (Killed expected) {
            world.steps.set(Steps.KILL, -1, null);
        }
        int had = 0;
        for (Row<EventMapper.Unit> row : world.phone.rows.values()) {
            had += row.tag.isEmpty() ? 0 : 1;
        }
        check(had > 5 && had < 30, "it had " + had);
        world.server.fetched = 0;
        world.sync();
        equal(world.server.fetched, 30 - had);
        equal(world.desk.history.size(), 0);
        world.settle("after the first download");
    }

    /** One event nobody can make sense of doesn't keep the others from syncing. */
    private static void strange() throws Exception {
        World<EventMapper.Unit> world = calendar(3);
        world.phone.edit("e0").rows.clear();
        title(world, "e1", "Surgery");
        world.phone.delete(world.phone.row("e2"));
        for (int i = 0; i < 4; i++) {
            world.sync();
        }
        world.settle("an event without anything");
        check(world.server.text("e0").contains("SUMMARY:Dentist") && world.server.text("e1").contains("SUMMARY:Surgery")
                && world.server.items.size() == 2, "others");
    }

    // ------------------------------------------------------------ cut off after every step

    /** One of everything that can be waiting for a sync. */
    private static World<EventMapper.Unit> busy() throws Exception {
        World<EventMapper.Unit> world = new World<>(EVENTS);
        for (int i = 0; i < 9; i++) {
            world.server.put("e" + i, named("id" + i, "Event " + i));
        }
        world.server.put("w", event("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=WEEKLY", "SUMMARY:Choir"));
        world.sync();
        world.phone.delete(world.phone.row("e8"));
        world.sync();
        restore(world, "h0");
        title(world, "e0", "Mine 0");
        title(world, "e1", "Mine 1");
        world.server.change("e1", "Main Street", "Elsewhere");
        start(world, "e2", 1);
        world.server.change("e2", "T150000", "T170000", "T160000", "T180000");
        world.phone.delete(world.phone.row("e3"));
        title(world, "e4", "Mine 4");
        world.server.delete("e4");
        world.phone.delete(world.phone.row("e5"));
        world.server.change("e5", "Main Street", "Elsewhere");
        world.server.change("e6", "Main Street", "Elsewhere");
        world.server.delete("e7");
        world.server.put("there", named("there", "Theirs"));
        EventWritingTests.cancel(world.phone.edit("w"), EventMapper.occurrenceMillis("20261222T090000Z"));
        world.phone.add(made("Party"));
        return world;
    }

    /** What is on the server in the end, whatever the new items are called and whenever it was sent. */
    private static String outcome(World<EventMapper.Unit> world) {
        List<String> out = new ArrayList<>();
        for (String[] item : world.server.items.values()) {
            out.add(item[1].replaceAll("new-\\d+", "new").replaceAll("\r\n(DTSTAMP|LAST-MODIFIED|CREATED):[^\r]*", ""));
        }
        Collections.sort(out);
        return out + " " + world.desk.questions.keySet();
    }

    private static void interruptions() throws Exception {
        for (int server = 0; server < 3; server++) {
            World<EventMapper.Unit> untouched = busy();
            untouched.server.trashBin = server != 1;
            untouched.server.rewrites = server == 2;
            untouched.settle("without interruption");
            String expected = outcome(untouched);
            equal(untouched.desk.questions.keySet().toString(), "[e2]");
            equal(untouched.server.items.size(), 10);
            for (int mode = Steps.KILL; mode <= Steps.DROP; mode++) {
                for (int then = 0; then < 5; then++) {
                    boolean happened = true;
                    int at = 0;
                    for (; happened; at++) {
                        World<EventMapper.Unit> world = busy();
                        world.server.trashBin = server != 1;
                        world.server.rewrites = server == 2;
                        String when = "server " + server + ", " + (mode == Steps.KILL ? "killed" : "cut off") + " at step "
                                + at + ", then " + then;
                        world.unsure = true;
                        world.steps.set(mode, at, null);
                        try {
                            world.sync();
                        } catch (Killed | DavException e) {
                            // That is the point.
                        }
                        happened = world.steps.happened;
                        world.steps.set(mode, -1, null);
                        Row<EventMapper.Unit> party = world.phone.rows.get(11L);
                        equal(party.content.rows.get(0).string(Events.TITLE), "Party");
                        if (then == 1) {
                            title(world, "e0", "Again");
                            title(world, party.file, "Big party");
                        } else if (then == 2) {
                            world.server.change("e0", "Main Street", "Elsewhere");
                        } else if (then == 3) {
                            world.phone.delete(world.phone.row("e0"));
                            world.phone.delete(party);
                        } else if (then == 4) {
                            world.server.delete("e0");
                        }
                        try {
                            world.settle(when);
                        } catch (AssertionError e) {
                            throw new AssertionError(when, e);
                        }
                        if (then == 0) {
                            equal(when + outcome(world), when + expected);
                        } else if (then == 1) {
                            check(world.server.text("e0").contains("SUMMARY:Again"), when);
                            check(world.server.text(party.file).contains("SUMMARY:Big party"), when);
                            equal(world.desk.questions.keySet().toString(), "[e2]");
                        } else if (then == 2) {
                            check(world.server.text("e0").contains("Elsewhere")
                                    && world.server.text("e0").contains("SUMMARY:Mine 0"), when);
                        } else if (then == 3) {
                            check(!world.server.items.containsKey("e0") && !world.phone.rows.containsValue(party), when);
                        } else {
                            // Either the edit was quicker, or it brings the event back.
                            check(world.server.items.containsKey("e0") || world.history().contains("removed")
                                    || world.server.items.size() == 10, when + world.history());
                        }
                        check(world.server.items.size() <= 10 && world.server.items.size() >= 8, when);
                    }
                    check(at > 50 || mode == Steps.DROP && at > 15, "too few steps: " + at);
                }
            }
        }
    }

    // ------------------------------------------------------------ anything at any time

    /** What a game needs to know about events or contacts. */
    private abstract static class Pieces<C> {
        final Kind<C> kind;

        Pieces(Kind<C> kind) {
            this.kind = kind;
        }

        /** Something another program has made, with a number in it that stays the same wherever it goes. */
        abstract String text(int number, Random random);

        /** The same, made on the phone. */
        abstract C made(int number, Random random);

        abstract String number(C content);

        /** Somebody types a word nobody else would. Returns the detail it belongs to. */
        abstract String type(C content, String word, Random random);

        /** Anything a calendar or contacts app can do. */
        abstract void edit(C content, Random random);

        /** Everything that can be read in it. */
        abstract String words(C content);

        /** Whether a detail may change because others were edited. */
        abstract boolean follows(String detail, Set<String> edited, String text);

        /** Whether something only reads differently after these details were edited, like the names of occurrences. */
        boolean moves(String detail, Set<String> edited, String old, String text) {
            return false;
        }

        /** Whether an occurrence has details of its own by now, but this one is still that of the series. */
        boolean usual(String detail, C content) {
            return false;
        }

        /** How many occurrences with details of their own don't belong to their series. */
        int odd(C content) {
            return 0;
        }
    }

    private static final Pieces<EventMapper.Unit> EVENT_PIECES = new Pieces<EventMapper.Unit>(EVENTS) {
        @Override
        String text(int number, Random random) {
            String text = EventWritingTests.text(random).replace("\r\nUID:x\r\n", "\r\nUID:their-" + number + "\r\n")
                    .replaceAll("\r\nLOCATION:[^\r]*", "");
            return text.replace("\r\nUID:their-", "\r\nLOCATION:#" + number + "\r\nUID:their-");
        }

        @Override
        EventMapper.Unit made(int number, Random random) {
            EventMapper.Unit unit = SyncTests.made("made");
            unit.rows.get(0).values.put(Events.EVENT_LOCATION, "#" + number);
            if (random.nextBoolean()) {
                // As calendar apps do it, not as a server's text would come out.
                unit.rows.get(0).values.put(Events.DTEND, null);
                unit.rows.get(0).values.put(Events.DURATION, "P3600S");
                unit.rows.get(0).values.put(Events.RRULE, "FREQ=WEEKLY");
            }
            return unit;
        }

        @Override
        String number(EventMapper.Unit content) {
            return content.rows.get(0).string(Events.EVENT_LOCATION);
        }

        @Override
        String type(EventMapper.Unit content, String word, Random random) {
            EventMapper.Row row = content.rows.get(random.nextInt(content.rows.size()));
            row = row.cancelled() ? content.row("") : row;
            boolean title = random.nextBoolean();
            row.values.put(title ? Events.TITLE : Events.DESCRIPTION, word);
            return (title ? EventMapper.TITLE : EventMapper.NOTES) + (row.occurrence.isEmpty() ? "" : "@" + row.occurrence);
        }

        @Override
        void edit(EventMapper.Unit content, Random random) {
            String number = number(content);
            EventWritingTests.edit(content, random);
            for (EventMapper.Row row : content.rows) {
                row.values.put(Events.EVENT_LOCATION, number);
            }
        }

        @Override
        String words(EventMapper.Unit content) {
            StringBuilder out = new StringBuilder();
            for (EventMapper.Row row : content.rows) {
                out.append(row.cancelled() ? "" : row.string(Events.TITLE) + " " + row.string(Events.DESCRIPTION) + " ");
            }
            return out.toString();
        }

        @Override
        boolean usual(String detail, EventMapper.Unit content) {
            String occurrence = EventMapper.occurrence(detail);
            String group = EventMapper.group(detail);
            EventMapper.Row row = content.row(occurrence);
            return !occurrence.isEmpty() && row != null && content.row("") != null && mapper().content(row, group)
                    .equals(mapper().content(EventMapper.usual(content.row(""), occurrence), group));
        }

        @Override
        int odd(EventMapper.Unit content) {
            return EventWritingTests.phantoms(content).size();
        }

        @Override
        boolean moves(String detail, Set<String> edited, String old, String text) {
            if (detail.equals(EventMapper.REMINDERS) && edited.contains(EventMapper.TIME)) {
                // Still the same alarms, some of which count from the end.
                List<String> before = new ArrayList<>(Arrays.asList(old.split("\r\n")));
                List<String> after = new ArrayList<>(Arrays.asList(text.split("\r\n")));
                for (List<String> lines : Arrays.asList(before, after)) {
                    for (java.util.Iterator<String> it = lines.iterator(); it.hasNext(); ) {
                        if (!it.next().startsWith("TRIGGER")) {
                            it.remove();
                        }
                    }
                }
                return before.equals(after);
            }
            if (detail.equals(EventMapper.SKIPS) && edited.contains(EventMapper.TIME)
                    && !edited.contains(EventMapper.REPEATS)) {
                // They move along, or are days instead of times now, so that two on one day are the same.
                // But none may be lost, unless the user has given it details of its own.
                List<Integer> before = dates(old, false);
                before.set(0, before.get(0) - (own(text) - own(old)));
                return dates(old, false).equals(dates(text, false)) || before.equals(dates(text, false))
                        || dates(old, true).equals(dates(text, true)) && text.contains("\r\nDTSTART;VALUE=DATE:");
            }
            return !EventMapper.occurrence(detail).isEmpty() && edited.contains(EventMapper.TIME)
                    || (!EventMapper.occurrence(detail).isEmpty() || detail.equals(EventMapper.SKIPS))
                    && edited.contains(EventMapper.REPEATS)
                    || detail.equals(EventMapper.SKIPS) && combined(edited, old, text);
        }

        /**
         * Whether the dates a series leaves out are the server's, with those of occurrences the user has
         * cancelled added, and those taken out to which the user has given details of their own.
         */
        private boolean combined(Set<String> edited, String old, String text) {
            try {
                EventMapper.Unit before = mapper().toPhone(old);
                EventMapper.Unit after = mapper().toPhone(text);
                if (before.row("") == null || after.row("") == null) {
                    return false;
                }
                Set<Long> added = EventMapper.times(after.row(""), Events.EXDATE);
                Set<Long> removed = EventMapper.times(before.row(""), Events.EXDATE);
                Set<Long> kept = new HashSet<>(added);
                kept.retainAll(removed);
                added.removeAll(kept);
                removed.removeAll(kept);
                for (String occurrence : EventMapper.occurrences(edited)) {
                    if (edited.contains(EventMapper.SKIP + "@" + occurrence)) {
                        added.remove(EventMapper.occurrenceMillis(occurrence));
                    }
                }
                for (EventMapper.Row row : after.rows) {
                    if (!row.occurrence.isEmpty() && !row.cancelled()) {
                        removed.remove(EventMapper.occurrenceMillis(row.occurrence));
                    }
                }
                return added.isEmpty() && removed.isEmpty();
            } catch (ContentLines.DamagedException e) {
                throw new AssertionError(e);
            }
        }

        /** How many occurrences have details of their own. */
        private int own(String text) {
            try {
                int out = 0;
                for (EventMapper.Row row : mapper().toPhone(text).rows) {
                    out += row.occurrence.isEmpty() || row.cancelled() ? 0 : 1;
                }
                return out;
            } catch (ContentLines.DamagedException e) {
                throw new AssertionError(e);
            }
        }

        /** How many dates a series leaves out, and how many extra ones it has. */
        private List<Integer> dates(String text, boolean days) {
            try {
                EventMapper.Row series = mapper().toPhone(text).row("");
                EventMapper.Span span = EventMapper.span(series);
                List<Integer> out = new ArrayList<>();
                for (String column : new String[]{Events.EXDATE, Events.RDATE}) {
                    Set<Object> dates = new HashSet<>();
                    for (Long time : EventMapper.times(series, column)) {
                        dates.add(!days ? (Object) time : TimeZones.local(time, span.allDay ? java.time.ZoneOffset.UTC
                                : java.time.ZoneId.of(series.string(Events.EVENT_TIMEZONE))).toLocalDate());
                    }
                    out.add(dates.size());
                }
                return out;
            } catch (ContentLines.DamagedException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        boolean follows(String detail, Set<String> edited, String text) {
            String occurrence = EventMapper.occurrence(detail);
            Set<String> series = set(EventMapper.TIME, EventMapper.REPEATS, EventMapper.SKIPS);
            boolean moved = !Collections.disjoint(edited, series);
            return !occurrence.isEmpty() && (moved || EventMapper.occurrences(edited).contains(occurrence))
                    || series.contains(detail) && (moved || !EventMapper.occurrences(edited).isEmpty())
                    // Some alarms count from the end.
                    || detail.equals(EventMapper.REMINDERS) && edited.contains(EventMapper.TIME)
                    || detail.equals(EventMapper.REPLY) && edited.contains(EventMapper.GUESTS)
                    || detail.equals(EventMapper.ANSWERS) && edited.contains(EventMapper.GUESTS);
        }
    };

    private static final Pieces<ContactMapper.Contact> CONTACT_PIECES = new Pieces<ContactMapper.Contact>(CONTACTS) {
        @Override
        String text(int number, Random random) {
            String text = ContactWritingTests.text(random).replaceAll("\r\nCATEGORIES:[^\r]*", "");
            return text.replace("\r\nEND:VCARD", "\r\nCATEGORIES:#" + number + "\r\nEND:VCARD");
        }

        @Override
        ContactMapper.Contact made(int number, Random random) {
            ContactMapper.Contact out = new ContactMapper.Contact();
            out.rows.add(new ContactMapper.Row(StructuredName.CONTENT_ITEM_TYPE).put(StructuredName.DISPLAY_NAME, "made"));
            out.labels.add("#" + number);
            return out;
        }

        @Override
        String number(ContactMapper.Contact content) {
            for (String label : content.labels) {
                if (label.startsWith("#")) {
                    return label;
                }
            }
            return "";
        }

        @Override
        String type(ContactMapper.Contact content, String word, Random random) {
            String[] kinds = {Note.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE};
            String kind = kinds[random.nextInt(kinds.length)];
            // It replaces everything else of its kind, so that it is clear what is left of it.
            content.rows.removeAll(content.rows(kind));
            content.rows.add(new ContactMapper.Row(kind).put(kind.equals(Note.CONTENT_ITEM_TYPE) ? Note.NOTE
                    : kind.equals(Email.CONTENT_ITEM_TYPE) ? Email.ADDRESS : Phone.NUMBER, word));
            return ContactMapper.group(kind);
        }

        @Override
        void edit(ContactMapper.Contact content, Random random) {
            ContactWritingTests.edit(content, random);
        }

        @Override
        String words(ContactMapper.Contact content) {
            StringBuilder out = new StringBuilder();
            for (ContactMapper.Row row : content.rows) {
                out.append(row.values.values()).append(' ');
            }
            return out.toString();
        }

        @Override
        boolean follows(String detail, Set<String> edited, String text) {
            // Who has no name is shown by a number or address.
            return detail.equals(ContactMapper.NAME) && !text.contains("\r\nFN:") && !text.contains("\r\nN:");
        }

        @Override
        boolean moves(String detail, Set<String> edited, String old, String text) {
            // There is no name that could be overwritten.
            return follows(detail, edited, old);
        }
    };

    /** Somebody on the phone, somebody else on the server, bad luck in between, and an umpire. */
    private static final class Game<C> implements Umpire {
        final Pieces<C> pieces;
        final Random random;
        final World<C> world;
        final DavFormat<C> format;
        /** What happened, for finding out why. */
        final List<String> story = new ArrayList<>();
        /** The words typed on the phone that have to be somewhere in the end, with item and detail. */
        final Map<String, String[]> typed = new LinkedHashMap<>();
        /** Every text that has ever been on the server. */
        final StringBuilder ever = new StringBuilder();
        /** The items somebody has deleted, on either side. */
        final Set<String> deleted = new HashSet<>();
        int numbers;
        int words;
        int restored;
        int unwritable;

        Game(Pieces<C> pieces, Random random) {
            this.pieces = pieces;
            this.random = random;
            world = new World<>(pieces.kind);
            format = world.format;
            world.server.umpire = this;
            world.unsure = true;
            world.server.trashBin = random.nextInt(3) > 0;
            world.server.tagsSaves = random.nextInt(3) > 0;
            world.server.rewrites = random.nextInt(4) == 0;
            for (int i = 1 + random.nextInt(3); i > 0; i--) {
                put();
            }
        }

        void fail(String what) {
            throw new AssertionError(what + "\n" + String.join("\n", story));
        }

        C content(String text) {
            try {
                return format.toPhone(text);
            } catch (ContentLines.DamagedException e) {
                throw new AssertionError(e);
            }
        }

        Fingerprint print(String text) {
            return format.fingerprint(content(text));
        }

        // ---- what the umpire watches

        @Override
        public void saving(String file, String old, String text) {
            ever.append(text.replace("\r\n ", "")).append('\n');
            Row<C> row = world.phone.row(file);
            Fingerprint after = print(text);
            String source = old;
            for (DavSyncEngine.Restore<C> restore : world.desk.restores.values()) {
                // What comes back in the server's own words may have been odd before.
                source = old == null && restore.newFile.equals(file) && !restore.text.isEmpty() ? restore.text : source;
            }
            if (pieces.odd(content(text)) > (source == null ? 0 : pieces.odd(content(source)))) {
                fail("makes an occurrence up\n" + source + text);
            }
            if (old == null) {
                if (row != null) {
                    String number = pieces.number(row.content);
                    for (String[] item : world.server.items.values()) {
                        if (item[1].contains(number + "\r\n")) {
                            fail("a second " + number);
                        }
                    }
                    row.seen = after;
                    for (Map.Entry<String, String> detail : row.edited.entrySet()) {
                        detail.setValue(after.part(detail.getKey()));
                    }
                }
                story.add("   creates " + file);
                return;
            }
            Fingerprint before = print(old);
            for (String detail : before.differences(after)) {
                String part = before.part(detail);
                boolean known = row.edited.containsKey(detail);
                if (!known && !pieces.follows(detail, row.edited.keySet(), old)) {
                    fail("changes " + detail + " of " + file + ", which nobody has edited: " + row.edited.keySet() + "\n" + old + text);
                }
                if (known && !part.equals(row.edited.get(detail)) && !row.own.contains(detail + "=" + part)
                        && !pieces.moves(detail, row.edited.keySet(), old, text)
                        && !(row.edited.get(detail).isEmpty() && pieces.usual(detail, content(old)))) {
                    fail("overwrites " + detail + " of " + file + ", which somebody else has changed\n" + old + text);
                }
                row.own.add(detail + "=" + after.part(detail));
            }
            story.add("   saves " + file + " " + before.differences(after));
        }

        @Override
        public void deleting(String file, String old) {
            Row<C> row = world.phone.row(file);
            if (row == null || !row.unwanted) {
                fail("deletes " + file + ", which the user hasn't deleted");
            }
            Fingerprint now = print(old);
            List<String> differences = row.seen.differences(now);
            Fingerprint shown = format.fingerprint(row.content);
            for (String detail : differences) {
                if (!format.minor(detail) && !row.own.contains(detail + "=" + now.part(detail)) && !now.part(detail).isEmpty()
                        && !shown.part(detail).equals(now.part(detail))
                        && !(row.seen.part(detail).isEmpty() && pieces.usual(detail, content(old)))) {
                    fail("deletes " + file + ", in which somebody has changed " + detail + "\n" + old);
                }
            }
            story.add("   deletes " + file);
        }

        // ---- what people do

        void put() {
            String text = pieces.text(++numbers, random);
            world.server.put("their-" + numbers, text);
            story.add("server: new #" + numbers);
        }

        private void note(Row<C> row, C old, String word, String where) {
            Fingerprint before = format.fingerprint(old);
            Set<String> changes = format.changes(before, row.content);
            Fingerprint after = format.fingerprint(row.content);
            row.dirty = true;
            for (String detail : changes) {
                row.edited.put(detail, row.seen.part(detail));
                // If somebody else makes the very same change, or takes back what the user has changed, it
                // isn't one the user has to know about.
                row.own.add(detail + "=" + after.part(detail));
                row.own.add(detail + "=" + before.part(detail));
            }
            String number = pieces.number(row.content);
            // Editing something again settles the question about it, whatever an occurrence is called by now.
            DavSyncEngine.Question<C> question = world.desk.questions.get(row.file);
            Set<String> settled = new HashSet<>();
            for (String detail : question == null ? Collections.<String>emptySet() : question.details) {
                if (!format.answered(format.named(Collections.singleton(detail), question.content, row.content),
                        changes).isEmpty()) {
                    settled.add(EventMapper.group(detail));
                }
            }
            for (java.util.Iterator<Map.Entry<String, String[]>> it = typed.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, String[]> one = it.next();
                String[] earlier = one.getValue();
                boolean answered = settled.contains(EventMapper.group(earlier[1]))
                        && pieces.words(question.content).contains(one.getKey());
                // Typed over, or gone along with an occurrence the user has moved away or cancelled.
                boolean over = pieces.words(old).contains(one.getKey())
                        && !pieces.words(row.content).contains(one.getKey());
                if (earlier[0].equals(number) && (over || changes.contains(earlier[1]) || answered
                        || pieces.follows(earlier[1], changes, ""))) {
                    it.remove();
                }
            }
            if (word != null) {
                typed.put(word, new String[]{number, where});
            }
        }

        void phone() {
            List<Row<C>> rows = new ArrayList<>();
            for (Row<C> row : world.phone.rows.values()) {
                if (!row.deleted) {
                    rows.add(row);
                }
            }
            int what = random.nextInt(10);
            if (rows.isEmpty() || what == 0) {
                Row<C> row = world.phone.add(pieces.made(++numbers, random));
                String word = "<" + ++words + ">";
                String where = pieces.type(row.content, word, random);
                typed.put(word, new String[]{"#" + numbers, where});
                story.add("phone: new #" + numbers + " " + word);
                return;
            }
            Row<C> row = rows.get(random.nextInt(rows.size()));
            String number = pieces.number(row.content);
            if (what == 1) {
                story.add("phone: deletes " + number + " " + row.file);
                deleted.add(number);
                world.phone.delete(row);
                for (java.util.Iterator<String[]> it = typed.values().iterator(); it.hasNext(); ) {
                    if (it.next()[0].equals(number)) {
                        it.remove();
                    }
                }
                return;
            }
            C old = row.content;
            row.content = pieces.kind.copy(old);
            if (what < 4) {
                pieces.edit(row.content, random);
                note(row, old, null, null);
                story.add("phone: edits " + number + " " + row.file + " "
                        + format.changes(format.fingerprint(old), row.content));
            } else {
                String word = (random.nextInt(20) == 0 ? "<BAD " : random.nextInt(40) == 0 ? "<POISON " : "<") + ++words + ">";
                String where = pieces.type(row.content, word, random);
                note(row, old, word, where);
                story.add("phone: types " + word + " in " + number + " " + row.file + " " + where);
            }
        }

        void server() {
            List<String> files = new ArrayList<>(world.server.items.keySet());
            int what = random.nextInt(10);
            if (files.isEmpty() || what == 0) {
                put();
                return;
            }
            String file = files.get(random.nextInt(files.size()));
            String text = world.server.text(file);
            if (what == 1) {
                story.add("server: deletes " + file);
                deleted.add(pieces.number(content(text)));
                world.server.delete(file);
                return;
            }
            try {
                C content = format.toPhone(text);
                Fingerprint before = format.fingerprint(content);
                if (what < 5) {
                    pieces.edit(content, random);
                } else {
                    pieces.type(content, "{" + ++words + "}", random);
                }
                Set<String> changes = format.unsaved(format.changes(before, content), content, format.toPhone(text));
                String out = format.merge(text, content, changes, world.now, new HashSet<String>());
                if (!out.equals(text)) {
                    sameAsMine(file, changes, print(text), content(out));
                    world.server.put(file, out);
                    ever.append(out.replace("\r\n ", "")).append('\n');
                    story.add("server: edits " + file + " " + changes);
                }
            } catch (DavFormat.UnwritableException e) {
                // Then this one doesn't do it.
            } catch (ContentLines.DamagedException e) {
                throw new AssertionError(e);
            }
        }

        /**
         * If somebody else makes the very same change to what the user saw, then so is everything that
         * comes along with it, like the end of a series that moves with its start.
         */
        private void sameAsMine(String file, Set<String> changes, Fingerprint before, C now) {
            Row<C> row = world.phone.row(file);
            if (row == null || row.seen == null) {
                return;
            }
            Fingerprint after = format.fingerprint(now);
            for (String detail : changes) {
                if (!row.own.contains(detail + "=" + after.part(detail))
                        && !format.unsaved(Collections.singleton(detail), row.content, now).isEmpty()) {
                    return;
                }
            }
            for (String detail : before.differences(after)) {
                if (before.part(detail).equals(row.seen.part(detail))) {
                    row.own.add(detail + "=" + after.part(detail));
                }
            }
        }

        private void insert(C content) {
            Row<C> row = world.phone.add(pieces.kind.copy(content));
            if (row.content instanceof EventMapper.Unit) {
                for (EventMapper.Row event : ((EventMapper.Unit) row.content).rows) {
                    event.values.put(Events.UID_2445, null);
                }
            }
        }

        /** Answers what has been asked, or only some of it. */
        void answer(boolean all) throws IOException {
            for (String file : new ArrayList<>(world.desk.questions.keySet())) {
                int what = random.nextInt(all ? 2 : 4);
                if (what > 1) {
                    continue;
                }
                DavSyncEngine.Question<C> question = world.desk.questions.get(file);
                Row<C> row = world.phone.row(file);
                Set<String> open = row == null || row.deleted ? Collections.<String>emptySet()
                        : DavSyncEngine.open(format, question, world.phone.local(row));
                if (open == null) {
                    continue;
                }
                world.desk.questions.remove(file);
                if (what == 0 || open.isEmpty()) {
                    world.desk.add("kept the server's", file, question.content, question.details);
                    story.add("phone: keeps the server's " + file + " " + question.details);
                } else {
                    Fingerprint before = format.fingerprint(row.content);
                    C content = format.combine(row.content, question.content, open);
                    Set<String> left = left(format, open, question.content, row.content, content);
                    check(left.isEmpty(), "kept mine, and it still differs in " + left);
                    row.content = content;
                    Set<String> changes = format.changes(before, row.content);
                    for (String detail : changes) {
                        row.edited.put(detail, row.seen.part(detail));
                    }
                    row.dirty = true;
                    story.add("phone: keeps mine " + file + " " + question.details + " as " + changes);
                }
            }
            for (String file : new ArrayList<>(world.desk.deleted.keySet())) {
                if (all || random.nextBoolean()) {
                    C content = world.desk.deleted.remove(file);
                    world.desk.add("left deleted", file, content, null);
                    if (random.nextBoolean()) {
                        Row<C> row = world.phone.row(file);
                        if (row == null || row.deleted) {
                            insert(content);
                        } else {
                            world.decisions.again.add(file);
                        }
                        story.add("phone: creates " + file + " again");
                    } else {
                        story.add("phone: leaves " + file + " deleted");
                    }
                }
            }
            List<Entry<C>> changes = new ArrayList<>();
            for (Entry<C> entry : world.desk.history.values()) {
                if (!entry.pending && !entry.restored && (entry.kind.equals("sent") || entry.kind.equals("kept the server's")
                        || entry.kind.equals("not sent") && entry.why == DavSyncEngine.REFUSED)) {
                    changes.add(entry);
                }
            }
            if (!changes.isEmpty() && random.nextInt(4) == 0) {
                press(changes.get(random.nextInt(changes.size())));
            }
            for (Map.Entry<String, Entry<C>> entry : new ArrayList<>(world.desk.history.entrySet())) {
                Entry<C> one = entry.getValue();
                if (one.restorable() && !one.pending && random.nextInt(all ? 2 : 6) == 0) {
                    String number = pieces.number(one.content);
                    boolean there = false;
                    for (String[] item : world.server.items.values()) {
                        there |= item[1].contains(number + "\r\n");
                    }
                    for (Row<C> row : world.phone.rows.values()) {
                        there |= pieces.number(row.content).equals(number);
                    }
                    for (DavSyncEngine.Restore<C> restore : world.desk.restores.values()) {
                        there |= pieces.number(restore.content).equals(number);
                    }
                    one.restored = true;
                    if (!there && !number.isEmpty()) {
                        world.desk.restores.put(entry.getKey(), new DavSyncEngine.Restore<>(entry.getKey(), one.file,
                                "back-" + ++restored + ".x", random.nextBoolean() ? one.original : "", one.content,
                                world.now, 0));
                        story.add("phone: restores " + one.file + " " + number);
                    }
                }
            }
        }

        /** Undo, or Use Mine. */
        private void press(Entry<C> entry) {
            Row<C> row = world.phone.row(entry.file);
            DavNote note = row == null ? null : DavNote.read(row.note);
            if (row == null || row.deleted || row.tag.isEmpty() && (note == null || note.attempts.isEmpty() && !note.fresh)) {
                return;
            }
            entry.restored = true;
            C old = row.content;
            C content = pressed(format, entry, old);
            if (content != old) {
                row.content = content;
                note(row, old, null, null);
                story.add("phone: takes back " + entry + " of " + entry.file + " as "
                        + format.changes(format.fingerprint(old), content));
            }
        }

        /** One sync, perhaps with something going wrong in the middle of it. */
        void sync() throws IOException {
            int fault = random.nextInt(6);
            int at = random.nextInt(60);
            story.add("sync" + (fault == 0 ? ", killed at " + at : fault == 1 ? ", cut off at " + at
                    : fault == 2 ? ", with somebody at work at " + at : ""));
            world.steps.set(fault, fault > 2 ? -1 : at, new Runnable() {
                @Override
                public void run() {
                    if (random.nextInt(3) == 0) {
                        server();
                    } else {
                        phone();
                    }
                }
            });
            world.server.losesAnswer = random.nextInt(8) == 0;
            decide();
            try {
                DavSyncEngine.Result result = world.sync();
                // As the questions do it: an answer goes until it is carried out.
                world.decisions.remove.clear();
                world.decisions.delete.retainAll(result.unfinished);
                world.decisions.putBack.retainAll(result.unfinished);
                world.decisions.again.retainAll(result.unfinished);
                world.decisions.asked.clear();
                world.decisions.asked.addAll(result.heldDeletions);
                check(Collections.disjoint(result.held, world.decisions.putBack), "asks, and does it all the same");
                for (String file : result.held) {
                    (random.nextBoolean() ? world.decisions.remove : world.decisions.putBack).add(file);
                }
                for (String file : result.heldDeletions) {
                    Row<C> row = world.phone.row(file);
                    if (random.nextBoolean()) {
                        world.decisions.delete.add(file);
                    } else if (row != null && row.deleted) {
                        DavSyncEngine.bringBack(world.phone, world.desk, world.phone.local(row));
                    }
                }
                for (String line : result.log) {
                    fail(line);
                }
            } catch (Killed | DavException e) {
                story.add("   stopped");
            } finally {
                world.steps.set(Steps.KILL, -1, null);
                world.server.losesAnswer = false;
            }
        }

        /** As if there were many more of them, so that the user was asked about some deletions. */
        private void decide() {
            for (Row<C> row : world.phone.rows.values()) {
                DavNote note = DavNote.read(row.note);
                if (row.file.isEmpty() || note != null && note.fresh || random.nextInt(4) > 0) {
                    continue;
                }
                if (row.deleted && !world.decisions.delete.contains(row.file)) {
                    world.decisions.asked.add(row.file);
                } else if (!row.deleted && !world.server.items.containsKey(row.file)) {
                    world.decisions.putBack.add(row.file);
                    story.add("phone: wants " + row.file + " back on the server");
                }
            }
        }

        void play() throws IOException {
            world.sync();
            world.server.refuses = "<BAD ";
            world.server.chokes = "<POISON ";
            for (int turn = 4 + random.nextInt(12); turn > 0; turn--) {
                for (int i = random.nextInt(3); i > 0; i--) {
                    phone();
                }
                for (int i = random.nextInt(3); i > 0; i--) {
                    server();
                }
                if (random.nextInt(3) == 0) {
                    answer(false);
                }
                if (random.nextInt(10) == 0) {
                    world.now += DavSyncEngine.DAY_MILLIS;
                }
                sync();
            }
            // The server is in a better mood now, and all questions get an answer.
            world.server.refuses = FakeServer.NOTHING;
            world.server.chokes = FakeServer.NOTHING;
            story.add("the end");
            for (int i = 0; i < 12; i++) {
                world.now += DavSyncEngine.DAY_MILLIS;
                answer(true);
                for (Row<C> row : world.phone.rows.values()) {
                    DavNote note = DavNote.read(row.note);
                    row.dirty |= note != null && !note.stuck.isEmpty();
                }
                DavSyncEngine.Result result = world.sync();
                check(result.unfinished.isEmpty(), "leaves something undone");
                // As in the app, an answer goes for the next sync only.
                world.decisions.again.clear();
                world.decisions.remove.clear();
                world.decisions.remove.addAll(result.held);
                world.decisions.delete.clear();
                world.decisions.delete.addAll(result.heldDeletions);
                world.decisions.putBack.clear();
            }
            answer(true);
            world.desk.restores.clear();
            for (Row<C> row : new ArrayList<>(world.phone.rows.values())) {
                if (!row.note.isEmpty()) {
                    // Nothing a calendar app would come up with, like a series whose occurrences have
                    // different hosts. It stays on the phone, and the user has been told.
                    story.add("phone: deletes what can't be sent: " + row.file);
                    check(world.history().contains("not created 3"), "stuck without a word");
                    deleted.add(pieces.number(row.content));
                    world.phone.delete(row);
                    unwritable++;
                }
            }
            world.settle("in the end");
            check(world.desk.questions.isEmpty() && world.desk.deleted.isEmpty(),
                    "still asking " + world.desk.questions.keySet() + " " + world.desk.deleted.keySet());
            everythingIsThere();
        }

        private void everythingIsThere() throws IOException {
            List<String> there = new ArrayList<>();
            for (Map.Entry<String, String[]> item : world.server.items.entrySet()) {
                there.add(pieces.number(content(item.getValue()[1])));
            }
            for (int i = 1; i <= numbers; i++) {
                int count = Collections.frequency(there, "#" + i);
                check(count <= 1, "#" + i + " is there " + count + " times");
                check(count == 1 || deleted.contains("#" + i), "#" + i + " is gone, and nobody has deleted it");
            }
            StringBuilder desk = new StringBuilder();
            for (Entry<C> entry : world.desk.history.values()) {
                if (entry.content != null) {
                    desk.append(pieces.words(entry.content));
                }
            }
            for (Map.Entry<String, String[]> word : typed.entrySet()) {
                check(ever.indexOf(word.getKey()) >= 0 || desk.indexOf(word.getKey()) >= 0,
                        word.getKey() + " is lost, typed in " + Arrays.toString(word.getValue()));
            }
        }
    }

    private static <C> int play(Pieces<C> pieces, int round) {
        Game<C> game = new Game<>(pieces, random(round));
        try {
            game.play();
            return game.unwritable;
        } catch (AssertionError | IOException | RuntimeException e) {
            throw new AssertionError((pieces == (Pieces<?>) EVENT_PIECES ? "events" : "contacts") + ", game " + round + ": "
                    + e.getMessage() + "\n" + String.join("\n", game.story), e);
        }
    }

    private static void games() {
        int seed = Integer.getInteger("seed", 0);
        int rounds = Integer.getInteger("rounds", 3000);
        int unwritable = 0;
        for (int round = 0; round < rounds; round++) {
            unwritable += play(EVENT_PIECES, seed + round);
            check(play(CONTACT_PIECES, seed + round) == 0, "a contact that can't be written");
        }
        check(unwritable <= 1 + rounds / 500, "too many events can't be written: " + unwritable);
    }
}
