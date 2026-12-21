package com.jpitsg.sysman;

import android.content.Context;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Writes down for the user what a sync of one calendar or address book does: into History with the
 * copies that let it be undone, as questions where only they can decide, and as notices about what
 * couldn't be saved.
 */
final class DavDesk<C> implements DavSyncEngine.Desk<C> {
    /** So many received changes are written in one go. */
    private static final int TOGETHER = 50;

    private final Context context;
    private final String accountId;
    private final DavAccounts.Place place;
    private final DavFormat<C> format;
    private final ZoneId zone = ZoneId.systemDefault();
    private final List<DavHistoryStore.Entry> received = new ArrayList<>();
    /** What was brought back a moment ago. That it arrives from the server is no news. */
    private final Set<String> restored = new HashSet<>();

    /** Whether the user has to be asked something new. */
    boolean asks;
    /** What couldn't be saved. */
    final List<DavNotifications.Notice> notices = new ArrayList<>();

    DavDesk(Context context, String accountId, DavAccounts.Place place, DavFormat<C> format) {
        this.context = context.getApplicationContext();
        this.accountId = accountId;
        this.place = place;
        this.format = format;
    }

    // ------------------------------------------------------------
    //  History
    // ------------------------------------------------------------

    private String title(C content) {
        String title = content == null ? "" : format.title(content);
        return place.isCalendar() ? DavCopy.title(title) : DavCopy.name(title);
    }

    private DavHistoryStore.Entry entry(String file, C content, String detail) {
        return new DavHistoryStore.Entry(accountId, place, file, title(content), detail);
    }

    private void add(DavHistoryStore.Entry entry, String copy) throws IOException {
        flush();
        DavHistoryStore.add(context, entry, copy);
    }

    /** Writes what was received, in time before anything else is added, so that the order is right. */
    void flush() throws IOException {
        List<DavHistoryStore.Entry> entries = new ArrayList<>(received);
        received.clear();
        DavHistoryStore.add(context, entries);
    }

    private void settled(String file) throws IOException {
        DavHistoryStore.settled(context, accountId, place.uri, file);
    }

    /** A sentence for events whose guests aren't told about them, or "". */
    private String notInvited(C content) {
        return place.isCalendar() && ((EventMapper) (Object) format).cannotInvite((EventMapper.Unit) content)
                ? ". " + DavText.notInvited(place.shared) : "";
    }

    @Override
    public String keep(String file, C content, Set<String> details, String original) throws IOException {
        DavHistoryStore.Entry entry = entry(file, content, details == null ? "Deleted on this phone"
                : "Changed on this phone" + DavText.changes(details, zone)
                + (details.contains(EventMapper.GUESTS) ? notInvited(content) : ""));
        entry.action = details == null ? DavHistoryStore.RESTORE : DavHistoryStore.UNDO;
        entry.details = details;
        entry.pending = true;
        add(entry, details == null ? DavCopy.write(content, original)
                : DavCopy.write(null, DavCopy.slim(original, details)));
        return entry.id;
    }

    @Override
    public void arrived(String id) throws IOException {
        DavHistoryStore.Entry entry = DavHistoryStore.find(context, id);
        if (entry != null && entry.pending) {
            if (entry.action.equals(DavHistoryStore.RESTORE)) {
                settled(entry.file);
            }
            DavHistoryStore.arrived(context, id);
        }
    }

    @Override
    public void dropped(String id) throws IOException {
        DavHistoryStore.dropped(context, id);
    }

    @Override
    public void sweep(Set<String> known) throws IOException {
        for (String id : DavHistoryStore.pending(context, accountId, place.uri)) {
            if (!known.contains(id)) {
                DavHistoryStore.dropped(context, id);
            }
        }
    }

    @Override
    public void created(String file, C content) throws IOException {
        add(entry(file, content, "Added on this phone" + notInvited(content)), "");
    }

    @Override
    public void delivered(String file, C content, String sent, String text) throws IOException {
        List<String> people = place.isCalendar() ? EventMapper.unreached(sent, text)
                : Collections.<String>emptyList();
        if (!people.isEmpty()) {
            add(entry(file, content, DavText.unreached(people)), "");
        }
    }

    @Override
    public void received(String file, C content, Collection<String> details) throws IOException {
        if (details == null) {
            settled(file);
            DavQuestions.Question question = DavQuestions.about(context, accountId, place.uri,
                    DavQuestions.DELETED_THERE, file);
            if (question != null) {
                // Somebody has brought it back on the server, without the user's changes.
                putAway(question, "Deleted on the server, and back again. Your version" + changed(question)
                        + " is saved here");
            }
            if (restored.remove(file)) {
                return;
            }
        }
        received.add(entry(file, content, details == null ? "New on the server"
                : "Changed on the server" + DavText.changes(details, zone)));
        if (received.size() >= TOGETHER) {
            flush();
        }
    }

    @Override
    public void removed(String file, C content) throws IOException {
        settled(file);
        DavHistoryStore.Entry entry = entry(file, content, "Deleted on the server");
        entry.action = DavHistoryStore.RESTORE;
        add(entry, DavCopy.write(content, ""));
    }

    @Override
    public void revived(String file, C content) throws IOException {
        settled(file);
        add(entry(file, content, "Deleted on the server while you changed it here, so it was put back there"), "");
        DavQuestions.Question question = DavQuestions.about(context, accountId, place.uri,
                DavQuestions.DELETED_THERE, file);
        if (question != null) {
            // Changed once more since it was asked about, without guests by now: it is back already.
            putAway(question, "Deleted on the server, and put back with your later changes. Your version from "
                    + "before is saved here");
        }
    }

    @Override
    public void renamed(String from, String to) throws IOException {
        DavHistoryStore.renamed(context, accountId, place.uri, from, to);
        DavQuestions.renamed(context, accountId, place.uri, from, to);
    }

    @Override
    public void returned(String file, C content, Collection<String> details) throws IOException {
        add(entry(file, content, "Deleted on this phone while it was changed on the server"
                + DavText.changes(details, zone) + ". It's back here"), "");
    }

    @Override
    public void notSent(String file, C content, Set<String> details, boolean deletion, int why) throws IOException {
        DavHistoryStore.Entry entry = entry(file, content,
                DavText.notSent(details, deletion, why, place.isCalendar(), zone));
        if (!deletion && (why == DavSyncEngine.REFUSED || why == DavSyncEngine.UPDATED)) {
            entry.action = DavHistoryStore.USE_MINE;
            entry.details = details;
        }
        add(entry, DavCopy.write(content, ""));
        notice(entry, why);
    }

    @Override
    public void notCreated(String file, C content, int why) throws IOException {
        DavHistoryStore.Entry entry = entry(file, content, DavText.notCreated(why, place.isCalendar()));
        add(entry, "");
        notice(entry, why);
    }

    /**
     * An app moved an event to another calendar, and it is back here.
     *
     * @param why one of the reasons in {@link DavText}
     */
    void notMoved(String file, C content, String target, int why) throws IOException {
        DavHistoryStore.Entry entry = entry(file, content, DavText.notMoved(target, why));
        add(entry, "");
        notices.add(new DavNotifications.Notice("“" + entry.title + "” couldn't be moved",
                "It's back in " + place.name + ". Tap to see why."));
    }

    private void notice(DavHistoryStore.Entry entry, int why) {
        notices.add(new DavNotifications.Notice("“" + entry.title + "” couldn't be saved on the server",
                "In " + place.name + ", because " + DavText.reason(why, place.isCalendar())
                        + ". Tap to see what has become of it."));
    }

    // ------------------------------------------------------------
    //  Questions
    // ------------------------------------------------------------

    @Override
    public DavSyncEngine.Question<C> question(String file) {
        DavQuestions.Question question = DavQuestions.about(context, accountId, place.uri, DavQuestions.CLASH, file);
        return question == null ? null : question(question);
    }

    private DavSyncEngine.Question<C> question(DavQuestions.Question question) {
        DavCopy copy = DavHistoryStore.copy(context, question.id);
        C content = copy == null ? null : copy.content(format);
        if (content == null) {
            // Without the user's version there is nothing left to choose.
            DavQuestions.remove(context, question.id);
            return null;
        }
        return new DavSyncEngine.Question<>(content, question.details);
    }

    @Override
    public void ask(String file, C content, Set<String> details) throws IOException {
        DavQuestions.Question question = DavQuestions.about(context, accountId, place.uri, DavQuestions.CLASH, file);
        if (details.isEmpty()) {
            if (question != null) {
                DavQuestions.remove(context, question.id);
            }
            return;
        }
        DavSyncEngine.Question<C> old = question == null ? null : question(question);
        if (old == null) {
            question = new DavQuestions.Question(DavQuestions.CLASH, accountId, place, Collections.singleton(file));
        }
        Fingerprint before = old == null ? null : format.fingerprint(old.content);
        Fingerprint now = format.fingerprint(content);
        for (String detail : details) {
            asks |= old == null || !old.details.contains(detail) || !before.part(detail).equals(now.part(detail));
        }
        question.details.clear();
        question.details.addAll(details);
        save(question, content);
    }

    @Override
    public void askAboutDeleted(String file, C content) throws IOException {
        DavQuestions.Question question = DavQuestions.about(context, accountId, place.uri,
                DavQuestions.DELETED_THERE, file);
        save(question != null ? question : new DavQuestions.Question(DavQuestions.DELETED_THERE, accountId, place,
                Collections.singleton(file)), content);
        asks = true;
        settled(file);
    }

    private void save(DavQuestions.Question question, C content) throws IOException {
        question.title = title(content);
        question.answer = "";
        question.version = UUID.randomUUID().toString();
        DavHistoryStore.saveCopy(context, question.id, DavCopy.write(content, ""));
        DavQuestions.save(context, question);
    }

    /** ", with the time changed," or nothing when it isn't known what was. */
    private String changed(DavQuestions.Question question) {
        String what = DavText.what(question.details, zone);
        return what.isEmpty() ? "" : " of " + what;
    }

    /** Moves the user's version from a question into History, where it stays for 30 days. */
    void putAway(DavQuestions.Question question, String detail) throws IOException {
        flush();
        putAway(context, question, detail);
    }

    static void putAway(Context context, DavQuestions.Question question, String detail) throws IOException {
        DavCopy copy = DavHistoryStore.copy(context, question.id);
        if (copy != null) {
            DavHistoryStore.Entry entry = new DavHistoryStore.Entry(question, detail);
            entry.action = DavHistoryStore.USE_MINE;
            entry.details = question.details.isEmpty() ? null : new LinkedHashSet<>(question.details);
            DavHistoryStore.add(context, entry, DavCopy.write(copy.event != null ? copy.event : copy.contact, ""));
        }
        DavQuestions.remove(context, question.id);
    }

    /** Clears away the questions that have answered themselves, now that the sync is over. */
    void settleQuestions(DavSyncEngine.Store<C> store) throws IOException {
        for (DavQuestions.Question question : DavQuestions.in(context, accountId, place.uri)) {
            if (!question.type.equals(DavQuestions.CLASH)) {
                continue;
            }
            DavSyncEngine.Local<C> item = store.read(question.file());
            if (item == null) {
                putAway(question, "Changed in two places, and gone since then. Your version" + changed(question)
                        + " is saved here");
            } else if (!item.touched) {
                DavSyncEngine.Question<C> open = question(question);
                Set<String> details = open == null ? null : DavSyncEngine.open(format, open, item);
                if (details == null || !details.isEmpty()) {
                    continue;
                }
                if (format.missing(open.details, open.content, item.content).isEmpty()) {
                    DavQuestions.remove(context, question.id);
                } else {
                    putAway(question, "Changed in two places, and the event doesn't take place then any more. "
                            + "Your version" + changed(question) + " is saved here");
                }
            }
        }
    }

    // ------------------------------------------------------------
    //  Bringing things back
    // ------------------------------------------------------------

    @Override
    public List<DavSyncEngine.Restore<C>> restores() throws IOException {
        List<DavSyncEngine.Restore<C>> out = new ArrayList<>();
        for (final DavHistoryStore.Entry entry : DavHistoryStore.restores(context, accountId, place.uri)) {
            DavCopy copy = DavHistoryStore.copy(context, entry.id);
            C content = copy == null ? null : copy.content(format);
            if (content == null) {
                finish(entry.id, "Couldn't be restored, because the copy is damaged", "");
                continue;
            }
            out.add(new DavSyncEngine.Restore<>(entry.id, entry.file, entry.newFile, copy.original, content,
                    entry.since, entry.failures));
        }
        Collections.sort(out, new Comparator<DavSyncEngine.Restore<C>>() {
            @Override
            public int compare(DavSyncEngine.Restore<C> a, DavSyncEngine.Restore<C> b) {
                return Integer.compare(a.failures, b.failures);
            }
        });
        return out;
    }

    private void finish(String id, final String outcome, final String action) throws IOException {
        DavHistoryStore.change(context, id, new DavHistoryStore.Change() {
            @Override
            public void apply(DavHistoryStore.Entry entry) {
                entry.outcome = outcome;
                entry.action = action;
                entry.newFile = "";
                entry.since = 0;
                entry.failures = 0;
            }
        });
    }

    @Override
    public void restored(DavSyncEngine.Restore<C> restore, int why) throws IOException {
        if (why == 0) {
            finish(restore.entry, "Restored", "");
            restored.add(restore.file);
            restored.add(restore.newFile);
            return;
        }
        finish(restore.entry, DavText.notRestored(why, place.isCalendar()), DavHistoryStore.RESTORE);
        notices.add(new DavNotifications.Notice("“" + title(restore.content) + "” couldn't be restored",
                "In " + place.name + ", because " + DavText.reason(why, place.isCalendar()) + "."));
    }

    @Override
    public void restoreFailed(DavSyncEngine.Restore<C> restore) throws IOException {
        DavHistoryStore.change(context, restore.entry, new DavHistoryStore.Change() {
            @Override
            public void apply(DavHistoryStore.Entry entry) {
                entry.failures++;
            }
        });
    }
}
