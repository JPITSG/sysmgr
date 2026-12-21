package com.jpitsg.sysman;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The sentences about events and contacts for History, questions and notifications. There is nothing
 * of Android in here, so they are tested without a phone.
 */
final class DavText {
    /** So many details are named, the rest is counted. */
    private static final int MOST_NAMES = 4;

    private DavText() {
    }

    // ------------------------------------------------------------
    //  What was changed
    // ------------------------------------------------------------

    /**
     * ": the time and the place", to go behind "Changed on the server". Empty when it can't be told
     * what changed, for which {@code details} may be null.
     */
    static String changes(Collection<String> details, ZoneId zone) {
        String what = what(details, zone);
        return what.isEmpty() ? "" : ": " + what;
    }

    /** "the time and the place", or "". */
    static String what(Collection<String> details, ZoneId zone) {
        Set<String> names = new LinkedHashSet<>();
        Set<String> occurrences = new LinkedHashSet<>();
        for (String detail : details == null ? new ArrayList<String>() : details) {
            if (EventMapper.occurrence(detail).isEmpty()) {
                names.add(name(detail));
            } else {
                occurrences.add(EventMapper.occurrence(detail));
            }
        }
        List<String> out = new ArrayList<>(names);
        if (out.size() > MOST_NAMES) {
            int more = out.size() - (MOST_NAMES - 1);
            out = new ArrayList<>(out.subList(0, MOST_NAMES - 1));
            out.add(more + " more details");
        }
        if (occurrences.size() == 1) {
            out.add("the occurrence on " + day(occurrences.iterator().next(), zone));
        } else if (!occurrences.isEmpty()) {
            out.add(occurrences.size() + " single occurrences");
        }
        return list(out);
    }

    /** "a, b and c". */
    static String list(List<String> names) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            out.append(i == 0 ? "" : i == names.size() - 1 ? " and " : ", ").append(names.get(i));
        }
        return out.toString();
    }

    /** "22 December" for an occurrence, named the way {@link EventMapper#occurrenceKey} does. */
    static String day(String occurrence, ZoneId zone) {
        long millis = EventMapper.occurrenceMillis(occurrence);
        LocalDate date = TimeZones.local(millis, occurrence.length() < 15 ? ZoneOffset.UTC : zone).toLocalDate();
        return DateTimeFormatter.ofPattern("d MMMM", Locale.US).format(date);
    }

    /** A detail in the middle of a sentence. */
    private static String name(String detail) {
        switch (detail) {
            case EventMapper.REPEATS:
                return "how it repeats";
            case EventMapper.SKIPS:
                return "the dates it leaves out";
            case EventMapper.BUSY:
                return "whether it keeps you busy";
            case EventMapper.PRIVACY:
                return "who may see it";
            case EventMapper.REPLY:
                return "your answer";
            case EventMapper.ANSWERS:
                return "what guests answered";
            case "phones":
                return "the phone numbers";
            case "emails":
                return "the email addresses";
            case "chat":
                return "the chat names";
            default:
                // The rest goes by the words people use for it.
                return "the " + detail;
        }
    }

    /** The same as a heading of its own. */
    static String heading(String detail) {
        switch (EventMapper.group(detail)) {
            case EventMapper.TIME:
                return "When";
            case EventMapper.PLACE:
                return "Where";
            case EventMapper.BUSY:
                return "Shown as";
            case EventMapper.REPLY:
                return "Your answer";
            case EventMapper.ANSWERS:
                return "Answers";
            case EventMapper.SKIPS:
                return "Left out";
            case EventMapper.SKIP:
            case EventMapper.OWN:
                return "This occurrence";
            case "phones":
                return "Phone";
            case "emails":
                return "Email";
            case "addresses":
                return "Address";
            case "websites":
                return "Website";
            case "dates":
                return "Date";
            case "relations":
                return "Relation";
            default:
                String group = EventMapper.group(detail);
                return Character.toUpperCase(group.charAt(0)) + group.substring(1);
        }
    }

    // ------------------------------------------------------------
    //  History
    // ------------------------------------------------------------

    /** Why a change doesn't reach the server, as a clause behind "because". */
    static String reason(int why, boolean calendar) {
        String place = calendar ? "calendar" : "address book";
        switch (why) {
            case DavSyncEngine.READ_ONLY:
                return "you can only look at this " + place;
            case DavSyncEngine.UNWRITABLE:
                return "it doesn't fit into the server's copy without damaging something else in it";
            case DavSyncEngine.CONFIDENTIAL:
                return "it is confidential and the server shows you only part of it";
            case DavSyncEngine.MOVED:
                return "it has been moved to another " + place;
            case DavSyncEngine.UPDATED:
                return "it was made before this app was updated";
            case DavSyncEngine.NO_OCCURRENCE:
                return "the event doesn't take place at that time any more";
            default:
                return "the server refused it";
        }
    }

    static String notSent(Collection<String> details, boolean deletion, int why, boolean calendar, ZoneId zone) {
        String because = ", because " + reason(why, calendar) + ". ";
        return deletion ? "Deleted on this phone, but not on the server" + because + "It's back here"
                : "Changed on this phone" + changes(details, zone) + ". Not sent" + because
                + (why == DavSyncEngine.MOVED ? "It is gone from here" : "The server's version is back");
    }

    /** Why guests don't hear of an event, for which there is nothing the app can do. */
    static String notInvited(boolean shared) {
        return "The guests don't get an email, because " + (shared ? "the profile of the calendar's owner"
                : "your profile") + " on the server has no email address";
    }

    static String unreached(List<String> people) {
        return "The server couldn't send an email about this to " + list(people);
    }

    static String notCreated(int why, boolean calendar) {
        return "Made on this phone. Not sent, because " + reason(why, calendar) + ". It stays on this phone only";
    }

    // Why an event that an app moved to another calendar goes back to its own.
    /** Only an occurrence was moved, without its series. */
    static final int MOVE_OCCURRENCE = 1;
    /** It has guests, and the other calendar belongs to somebody else, who would be their host then. */
    static final int MOVE_OWNER = 2;
    /** The server doesn't move it, and making it anew would send emails to its guests. */
    static final int MOVE_GUESTS = 3;
    /** Nothing can be deleted in its own calendar. */
    static final int MOVE_HOME_READ_ONLY = 4;
    /** Nothing can be added to the other one. */
    static final int MOVE_READ_ONLY = 5;
    /** Others see only part of it in the calendar that is shared with them. */
    static final int MOVE_CONFIDENTIAL = 6;

    /** Why an event that an app moved to another calendar is back in its own. */
    static String notMoved(String target, int why) {
        String to = "“" + target + "”";
        if (why == MOVE_OCCURRENCE) {
            return "One of its occurrences was moved to " + to + " on this phone. Only a whole event can go to "
                    + "another calendar, so it's back here";
        }
        return "Moved to " + to + " on this phone. Not moved, because " + (why == MOVE_OWNER
                ? "it has guests, and the two calendars belong to different people" : why == MOVE_GUESTS
                ? "the server can't move it, and making it anew would send emails to its guests"
                : why == MOVE_HOME_READ_ONLY ? "you can only look at this calendar"
                : why == MOVE_READ_ONLY ? "you can only look at " + to
                : "it is confidential and the server shows you only part of it") + ". It's back here";
    }

    static String notRestored(int why, boolean calendar) {
        return "Couldn't be restored, because " + reason(why, calendar);
    }

    // ------------------------------------------------------------
    //  Questions
    // ------------------------------------------------------------

    /** "3 events" or "1 contact". */
    static String count(int count, boolean calendar) {
        return String.format(Locale.US, "%,d ", count) + (calendar ? count == 1 ? "event" : "events"
                : count == 1 ? "contact" : "contacts");
    }

    /** "Which time should stay?" */
    static String which(Collection<String> details) {
        Set<String> groups = new LinkedHashSet<>();
        for (String detail : details) {
            groups.add(EventMapper.group(detail));
        }
        if (groups.size() == 1) {
            String name = name(groups.iterator().next());
            if (name.startsWith("the ") && !name.endsWith("s") && !name.contains(" it ")) {
                return "Which " + name.substring(4) + " should stay?";
            }
        }
        return "Which version should stay?";
    }
}
