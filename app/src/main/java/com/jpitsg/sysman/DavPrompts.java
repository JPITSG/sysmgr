package com.jpitsg.sysman;

import android.content.Context;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What the user can decide about events and contacts: the questions that came up while syncing, and
 * the buttons in History. Both are put into words here, and carried out.
 *
 * <p>All of it reads and writes Android's storage, so it belongs on the worker of {@link DavManager}.
 * A sync may run at the same time. That does no harm: every write checks that the item is still what
 * it was when it was read, and what comes of a decision is an ordinary edit, which the next sync sends.
 */
final class DavPrompts {
    private static final String CHANGED = "This has changed in the meantime, so nothing was done. "
            + "Please look at it again.";
    private static final String TOO_EARLY = "The server's version isn't on this phone yet. "
            + "Let it sync once more, then choose.";
    private static final String BUSY = "This is being changed right now, so nothing was done. "
            + "Try again in a moment.";
    /** How often a sync may be quicker. */
    private static final int ROUNDS = 5;
    /** So many details are compared one by one. */
    private static final int MOST_DIFFERENCES = 8;
    private static final int MOST_LETTERS = 300;

    /** Something to decide, ready to be shown. */
    static final class Prompt {
        final String title;
        final String message;
        /** What the two versions are called. */
        String first = "This phone";
        String second = "Server";
        final List<Difference> differences = new ArrayList<>();
        /** The buttons, the most likely one first. None when there is only something to say. */
        final List<Choice> choices = new ArrayList<>();

        Prompt(String title, String message) {
            this.title = title;
            this.message = message;
        }
    }

    /** One detail in both versions. */
    static final class Difference {
        final String heading;
        final String first;
        final String second;

        private Difference(String heading, String first, String second) {
            this.heading = heading;
            this.first = first;
            this.second = second;
        }
    }

    /** One way to go on. */
    abstract static class Choice {
        final String label;
        /** Whether something gets lost by it. */
        final boolean danger;
        final String accountId;

        private Choice(String label, boolean danger, String accountId) {
            this.label = label;
            this.danger = danger;
            this.accountId = accountId;
        }

        /** Returns what the user has to know, or "" when all went well. */
        abstract String carryOut(Context context) throws IOException;
    }

    private DavPrompts() {
    }

    // ------------------------------------------------------------
    //  Questions
    // ------------------------------------------------------------

    /** Null when there is nothing left to decide. */
    static Prompt of(Context context, DavQuestions.Question shown) throws IOException {
        DavQuestions.Question question = DavQuestions.find(context, shown.id);
        DavAccounts.Account account = DavAccounts.find(context, shown.accountId);
        DavAccounts.Place place = account == null ? null : account.place(shown.placeUri);
        if (question == null || !question.answer.isEmpty() || place == null || !place.enabled) {
            return null;
        }
        DavStore<?> store = DavStore.of(context, account, place);
        switch (question.type) {
            case DavQuestions.GONE:
                return gone(store, question);
            case DavQuestions.DELETED_HERE:
                return deletedHere(store, question);
            case DavQuestions.DELETED_THERE:
                return deletedThere(context, store, question);
            default:
                return clash(context, store, question);
        }
    }

    /** A choice that the next sync carries out. */
    private static Choice later(String label, boolean danger, final DavQuestions.Question question,
                                final String answer) {
        return new Choice(label, danger, question.accountId) {
            @Override
            String carryOut(Context context) throws IOException {
                DavQuestions.answer(context, question, answer);
                return "";
            }
        };
    }

    private static Prompt gone(DavStore<?> store, DavQuestions.Question question) throws IOException {
        boolean one = question.files.size() == 1;
        boolean guests = !store.place.readOnly && anyGuests(store, question.files);
        Prompt out = new Prompt("Remove " + DavText.count(question.files.size(), question.calendar)
                + " from this phone?", "The server no longer lists " + (one ? "it" : "them") + " in "
                + store.place.name + ". What you remove stays under History for 30 days." + (guests
                ? " If you put events back, their guests get a new invitation by email." : ""));
        out.choices.add(later("Remove from Phone", true, question, DavQuestions.REMOVE));
        if (!store.place.readOnly) {
            out.choices.add(later("Put Back on Server", false, question, DavQuestions.PUT_BACK));
        }
        return out;
    }

    private static Prompt deletedHere(final DavStore<?> store, final DavQuestions.Question question)
            throws IOException {
        int count = question.files.size();
        boolean one = count == 1;
        Prompt out = new Prompt("Delete " + DavText.count(count, question.calendar) + " on the server?",
                (one ? "It was" : "They were") + " deleted on this phone but " + (one ? "is" : "are")
                        + " still on the server, in " + store.place.name
                        + ". What you delete stays under History on this phone for 30 days."
                        + (anyGuests(store, question.files) ? " Guests are told by email that it's off." : ""));
        out.choices.add(later("Delete on Server", true, question, DavQuestions.DELETE));
        out.choices.add(new Choice("Bring " + (one ? "It" : "Them") + " Back", false, question.accountId) {
            @Override
            String carryOut(Context context) throws IOException {
                bringBack(context, store, question);
                DavQuestions.remove(context, question.id);
                return "";
            }
        });
        return out;
    }

    private static <C> void bringBack(Context context, DavStore<C> store, DavQuestions.Question question)
            throws IOException {
        DavDesk<C> desk = new DavDesk<>(context, question.accountId, store.place, store.format());
        for (String file : question.files) {
            DavSyncEngine.Local<C> item = store.read(file);
            if (item != null && item.deleted) {
                DavSyncEngine.bringBack(store, desk, item);
            }
        }
    }

    private static <C> boolean anyGuests(DavStore<C> store, Collection<String> files) throws IOException {
        for (String file : store.place.isCalendar() ? files : new ArrayList<String>()) {
            DavSyncEngine.Local<C> item = store.read(file);
            if (item != null && emails(store, item.content)) {
                return true;
            }
        }
        return false;
    }

    /** The user's version of something, saved beside a question or an entry. Null when it can't be read. */
    private static <C> C saved(Context context, DavStore<C> store, String id) {
        DavCopy copy = DavHistoryStore.copy(context, id);
        return copy == null ? null : copy.content(store.format());
    }

    private static <C> Prompt clash(Context context, final DavStore<C> store, final DavQuestions.Question question)
            throws IOException {
        final C mine = saved(context, store, question.id);
        DavSyncEngine.Local<C> item = mine == null ? null : store.read(question.file());
        if (mine == null) {
            DavQuestions.remove(context, question.id);
            return null;
        }
        if (item == null || item.deleted) {
            return new Prompt("“" + question.title + "” is gone by now", "It was deleted since then. Your version "
                    + "moves to History with the next sync, and can be brought back from there.");
        }
        final Wanted<C> wanted = new Wanted<C>() {
            @Override
            public Set<String> in(DavSyncEngine.Local<C> item) {
                return DavSyncEngine.open(store.format(), new DavSyncEngine.Question<>(mine, question.details), item);
            }
        };
        Set<String> details = wanted.in(item);
        if (details == null) {
            return new Prompt(DavNotifications.title(question), TOO_EARLY);
        }
        if (details.isEmpty()) {
            DavQuestions.remove(context, question.id);
            return null;
        }
        Prompt out = new Prompt(DavNotifications.title(question), where(store, mine, item.content, details) + " "
                + (store.place.readOnly ? "By now you can only look at it, so only the server's version can stay."
                : DavText.which(details) + (emails(store, item.content)
                ? " If it is yours, the guests get an update by email." : "")));
        for (String detail : details) {
            String here = named(store, detail, mine, item.content);
            compare(out, details.size(), here, value(context, store, mine, named(store, here, item.content, mine)),
                    value(context, store, item.content, here));
        }
        out.second = "Server, shown for now";
        if (!store.place.readOnly) {
            out.choices.add(new Choice("Keep Mine", false, question.accountId) {
                @Override
                String carryOut(Context context) throws IOException {
                    if (!current(context, question)) {
                        return CHANGED;
                    }
                    int outcome = put(store, question.file(), mine, wanted);
                    if (outcome == DONE) {
                        DavQuestions.remove(context, question.id);
                    }
                    return outcome == DONE ? "" : outcome == EARLY ? TOO_EARLY : outcome == GONE ? CHANGED : BUSY;
                }
            });
        }
        out.choices.add(new Choice("Keep Server's", false, question.accountId) {
            @Override
            String carryOut(Context context) throws IOException {
                if (!current(context, question)) {
                    return CHANGED;
                }
                DavDesk.putAway(context, question, "Changed in two places"
                        + DavText.changes(question.details, ZoneId.systemDefault())
                        + ". You kept the server's version. Yours is saved here");
                return "";
            }
        });
        return out;
    }

    private static <C> Prompt deletedThere(Context context, final DavStore<C> store,
                                           final DavQuestions.Question question) {
        final C mine = saved(context, store, question.id);
        if (mine == null) {
            DavQuestions.remove(context, question.id);
            return null;
        }
        Prompt out = new Prompt(DavNotifications.title(question), where(store, mine, mine, new HashSet<String>())
                + " You had changed it on this phone. " + (store.place.readOnly
                ? "By now you can only look at this calendar, so it can't be created again."
                : "If you create it again, with your changes, the guests get a new invitation by email."));
        if (!store.place.readOnly) {
            out.choices.add(new Choice("Create Again", false, question.accountId) {
                @Override
                String carryOut(Context context) throws IOException {
                    if (!current(context, question)) {
                        return CHANGED;
                    }
                    DavSyncEngine.Local<C> item = store.read(question.file());
                    if (item != null && !item.deleted) {
                        // Edited once more while this was open, so it is still here and waits to be sent.
                        DavQuestions.answer(context, question, DavQuestions.CREATE);
                        return "";
                    }
                    // Chosen once, so that it doesn't become two if this is cut short.
                    String file = question.newFile.isEmpty() ? UUID.randomUUID() + ".ics" : question.newFile;
                    question.newFile = file;
                    DavQuestions.save(context, question);
                    store.insert(file, mine);
                    DavQuestions.remove(context, question.id);
                    return "";
                }
            });
        }
        out.choices.add(new Choice("Leave Deleted", false, question.accountId) {
            @Override
            String carryOut(Context context) throws IOException {
                if (!current(context, question)) {
                    return CHANGED;
                }
                DavDesk.putAway(context, question, "Deleted on the server, and you left it deleted. "
                        + "Your version is saved here");
                return "";
            }
        });
        return out;
    }

    /** Whether the question is still the one that was shown. */
    private static boolean current(Context context, DavQuestions.Question shown) {
        DavQuestions.Question now = DavQuestions.find(context, shown.id);
        return now != null && now.version.equals(shown.version) && now.answer.isEmpty();
    }

    // ------------------------------------------------------------
    //  History
    // ------------------------------------------------------------

    /** Whether anything can be put back where an entry comes from. */
    static boolean possible(List<DavAccounts.Account> accounts, DavHistoryStore.Entry entry) {
        for (DavAccounts.Account account : accounts) {
            DavAccounts.Place place = account.id.equals(entry.accountId) ? account.place(entry.placeUri) : null;
            if (place != null) {
                return place.enabled && !place.gone && !place.readOnly;
            }
        }
        return false;
    }

    /** What pressing the button of an entry would do. Null when it has been done by now. */
    static Prompt of(Context context, DavHistoryStore.Entry shown) throws IOException {
        DavHistoryStore.Entry entry = DavHistoryStore.find(context, shown.id);
        if (entry == null || entry.action.isEmpty() || !entry.newFile.isEmpty()) {
            return null;
        }
        DavAccounts.Account account = DavAccounts.find(context, entry.accountId);
        if (!possible(DavAccounts.read(context), entry)) {
            return new Prompt("“" + entry.title + "” can't be put back", entry.place
                    + " isn't synced with this phone any more, or you can only look at it.");
        }
        return of(context, DavStore.of(context, account, account.place(entry.placeUri)), entry);
    }

    private static <C> Prompt of(Context context, final DavStore<C> store, final DavHistoryStore.Entry entry)
            throws IOException {
        final C saved = saved(context, store, entry.id);
        if (saved == null) {
            return new Prompt("“" + entry.title + "” can't be put back", "The copy that was saved can't be read.");
        }
        DavSyncEngine.Local<C> item = store.read(entry.file);
        boolean here = item != null && !item.deleted;
        if (entry.action.equals(DavHistoryStore.RESTORE)) {
            if (here) {
                finish(context, entry, "It is back");
                return null;
            }
            Prompt out = new Prompt("Restore “" + entry.title + "”?", "It goes back to " + store.place.name
                    + ", on the server and on this phone." + invitation(store, saved));
            out.choices.add(new Choice("Restore", false, entry.accountId) {
                @Override
                String carryOut(Context context) throws IOException {
                    restore(context, entry, store.place.isCalendar());
                    return "";
                }
            });
            return out;
        }
        final boolean mine = entry.action.equals(DavHistoryStore.USE_MINE);
        if (!here) {
            final String kind = store.place.isCalendar() ? "event" : "contact";
            Prompt out = new Prompt("“" + entry.title + "” isn't there any more", "You can add "
                    + (mine ? "your version" : "the version from before your change") + " to " + store.place.name
                    + " as a new " + kind + "." + invitation(store, saved));
            out.choices.add(new Choice(store.place.isCalendar() ? "Add as New Event" : "Add as New Contact", false,
                    entry.accountId) {
                @Override
                String carryOut(Context context) throws IOException {
                    // Called after the entry, so that it can't become two if this is cut short.
                    store.insert(entry.id + (store.place.isCalendar() ? ".ics" : ".vcf"), saved);
                    finish(context, entry, "Added as a new " + kind);
                    return "";
                }
            });
            return out;
        }
        final Set<String> all = entry.details == null ? store.format().fingerprint(saved).groups() : mine
                ? entry.details : store.format().undoing(entry.details, saved, item.content);
        final Wanted<C> wanted = new Wanted<C>() {
            @Override
            public Set<String> in(DavSyncEngine.Local<C> item) {
                // What the phone shows is about to be replaced while there is no tag.
                return item.tag.isEmpty() && item.note.attempts.isEmpty() && !item.note.fresh ? null
                        : store.format().differing(all, saved, item.content);
            }
        };
        Set<String> details = wanted.in(item);
        if (details == null) {
            return new Prompt("Not right now", TOO_EARLY);
        }
        if (details.isEmpty()) {
            finish(context, entry, store.format().missing(all, saved, item.content).isEmpty()
                    ? "It is like that by now" : "The event doesn't take place then any more");
            return null;
        }
        Prompt out = new Prompt(mine ? "Use your version of “" + entry.title + "”?" : "Undo this change to “"
                + entry.title + "”?", where(store, saved, item.content, details) + " This goes to the server, too."
                + (emails(store, item.content) ? " The guests get an update by email." : ""));
        for (String detail : details) {
            String now = named(store, detail, saved, item.content);
            compare(out, details.size(), now, value(context, store, item.content, now),
                    value(context, store, saved, named(store, now, item.content, saved)));
        }
        out.first = "Now";
        out.second = mine ? "Yours" : "Before";
        out.choices.add(new Choice(mine ? "Use Mine" : "Undo Change", false, entry.accountId) {
            @Override
            String carryOut(Context context) throws IOException {
                int outcome = put(store, entry.file, saved, wanted);
                if (outcome == DONE) {
                    finish(context, entry, mine ? "You put it back" : "You undid this");
                }
                return outcome == DONE ? "" : outcome == EARLY ? TOO_EARLY : outcome == GONE ? CHANGED : BUSY;
            }
        });
        return out;
    }

    private static void restore(Context context, DavHistoryStore.Entry shown, final boolean calendar)
            throws IOException {
        DavHistoryStore.change(context, shown.id, new DavHistoryStore.Change() {
            @Override
            public void apply(DavHistoryStore.Entry entry) {
                if (entry.action.equals(DavHistoryStore.RESTORE) && entry.newFile.isEmpty()) {
                    entry.newFile = UUID.randomUUID() + (calendar ? ".ics" : ".vcf");
                    entry.since = System.currentTimeMillis();
                    entry.failures = 0;
                    entry.outcome = "";
                }
            }
        });
    }

    private static void finish(Context context, DavHistoryStore.Entry entry, final String outcome)
            throws IOException {
        DavHistoryStore.change(context, entry.id, new DavHistoryStore.Change() {
            @Override
            public void apply(DavHistoryStore.Entry entry) {
                entry.action = "";
                entry.outcome = outcome;
            }
        });
    }

    /** What the saved copy of an entry says, or "". */
    static String describe(Context context, DavHistoryStore.Entry entry) {
        DavCopy copy = DavHistoryStore.copy(context, entry.id);
        if (copy == null) {
            return "";
        }
        DavAccounts.Account account = DavAccounts.find(context, entry.accountId);
        DavAccounts.Place place = account == null ? null : account.place(entry.placeUri);
        DavFormat<?> format = place != null ? DavStore.of(context, account, place).format()
                : entry.calendar ? new EventMapper(ZoneId.systemDefault(), "") : new ContactMapper();
        String text = DavCopy.describe(context, copy, format, entry.details);
        return text.isEmpty() || entry.details == null ? text
                : (copy.event == null && copy.contact == null ? "Before:\n" : "Your version:\n") + text;
    }

    // ------------------------------------------------------------
    //  Both
    // ------------------------------------------------------------

    private static final int DONE = 0;
    private static final int GONE = 1;
    private static final int EARLY = 2;
    private static final int MISSED = 3;

    /** The details that are to be put into an item as it is right now. Null when it is too early to tell. */
    private interface Wanted<C> {
        Set<String> in(DavSyncEngine.Local<C> item);
    }

    /** Puts some details of a saved version into an item, as an edit that the next sync sends. */
    private static <C> int put(DavStore<C> store, String file, C version, Wanted<C> wanted) throws IOException {
        for (int round = 0; round < ROUNDS; round++) {
            DavSyncEngine.Local<C> item = store.read(file);
            if (item == null || item.deleted) {
                return GONE;
            }
            Set<String> details = wanted.in(item);
            if (details == null) {
                return EARLY;
            }
            if (details.isEmpty() || store.apply(item, store.format().combine(item.content, version, details))) {
                return DONE;
            }
        }
        return MISSED;
    }

    /** Whether the server tells guests by email when this is changed. */
    private static <C> boolean emails(DavStore<C> store, C content) {
        return store.place.isCalendar()
                && ((EventMapper) (Object) store.format()).writesToGuests((EventMapper.Unit) content);
    }

    private static <C> String invitation(DavStore<C> store, C content) {
        return emails(store, content) ? " The guests get a new invitation by email." : "";
    }

    /** What one version calls a detail of another. An occurrence has another name once its series was moved. */
    private static <C> String named(DavStore<C> store, String detail, C from, C to) {
        return store.format().named(Collections.singleton(detail), from, to).iterator().next();
    }

    /**
     * "22 December, in Personal."
     *
     * @param details the way {@code saved} calls them
     */
    private static <C> String where(DavStore<C> store, C saved, C now, Set<String> details) {
        if (!store.place.isCalendar()) {
            return "In " + store.place.name + ".";
        }
        EventMapper.Unit unit = (EventMapper.Unit) now;
        String occurrence = "";
        for (String detail : details) {
            occurrence = occurrence.isEmpty() ? EventMapper.occurrence(named(store, detail, saved, now)) : occurrence;
        }
        if (occurrence.isEmpty() && !unit.rows.isEmpty()) {
            EventMapper.Span span = EventMapper.span(unit.rows.get(0));
            occurrence = EventMapper.occurrenceKey(span.start, span.allDay);
        }
        return occurrence.isEmpty() ? "In " + store.place.name + "."
                : DavText.day(occurrence, ZoneId.systemDefault()) + ", in " + store.place.name + ".";
    }

    private static void compare(Prompt out, int count, String detail, String first, String second) {
        if (out.differences.size() < MOST_DIFFERENCES) {
            String occurrence = EventMapper.occurrence(detail);
            out.differences.add(new Difference(DavText.heading(detail) + (occurrence.isEmpty() ? ""
                    : " on " + DavText.day(occurrence, ZoneId.systemDefault())), first, second));
        } else if (out.differences.size() == MOST_DIFFERENCES) {
            out.differences.add(new Difference("And " + (count - MOST_DIFFERENCES) + " more", "", ""));
        }
    }

    private static <C> String value(Context context, DavStore<C> store, C content, String detail) {
        String value = DavCopy.value(context, content, detail, store.format()).trim();
        return value.isEmpty() ? "Nothing" : value.length() > MOST_LETTERS
                ? value.substring(0, MOST_LETTERS) + "…" : value;
    }
}
