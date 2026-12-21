package com.jpitsg.sysman;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What stands beside an event or contact while a change to it is on its way to the server.
 *
 * <p>It is written down before anything is sent. When the connection drops after that, nobody knows
 * whether the server got the change; the note is what lets the next sync find out, instead of
 * taking the phone's own change for somebody else's.
 */
final class DavNote {
    /** Stuck because the calendar or address book can only be viewed. Tried again once that changes. */
    static final String STUCK_READ_ONLY = "read_only";
    /** Stuck because the server won't have it. Tried again after the next edit. */
    static final String STUCK_REFUSED = "refused";
    /** So many attempts are remembered; older ones have long been settled by a newer look. */
    private static final int MAX_ATTEMPTS = 3;
    /** Stands in an attempt for what the server's text says about a detail that wasn't part of it. */
    private static final String NOT_SENT = "-";
    /** The same for a detail the server's text has no place for, which the user has to hear of. */
    private static final String HOMELESS = "?";

    /** The item has never been on the server, as far as is known. */
    boolean fresh;
    /** Why a new item stays on this phone only, or "". */
    String stuck = "";
    /** How often the server turned this change down, and since when. */
    int refusals;
    long since;
    final List<Attempt> attempts = new ArrayList<>();

    /** Whether the server may have been told already to delete the item. */
    boolean deleting() {
        for (Attempt attempt : attempts) {
            if (attempt.deletion) {
                return true;
            }
        }
        return false;
    }

    /** One try to save or delete something, of which the answer may have been lost. */
    static final class Attempt {
        /** The History entry that holds what was replaced, or "". */
        final String entry;
        final boolean deletion;
        /** The version it was meant to replace, as a check value. */
        private final String base;
        /** By detail: the check value of what the phone said, and of what the server's text says then. */
        private final Map<String, String[]> parts = new LinkedHashMap<>();

        private Attempt(String entry, boolean deletion, String base) {
            this.entry = entry;
            this.deletion = deletion;
            this.base = base;
        }

        /** @param tag the version that is to be deleted */
        static Attempt deletion(String entry, String tag) {
            return new Attempt(entry, true, Fingerprint.hash(tag));
        }

        /**
         * @param tag the version that is to be replaced, "" when there is none yet
         * @param details what it changes; everything else is the same before and after
         * @param others what else isn't on the phone any more the way it was when both were last in step
         * @param homeless what was to be sent as well, but has no place in the server's text
         */
        static Attempt saving(String entry, String tag, Set<String> details, Collection<String> others,
                              Collection<String> homeless, Fingerprint phone, Fingerprint sent) {
            Attempt out = new Attempt(entry, false, Fingerprint.hash(tag));
            for (String detail : others) {
                out.parts.put(detail, new String[]{phone.part(detail), NOT_SENT});
            }
            for (String detail : details) {
                out.parts.put(detail, new String[]{phone.part(detail), sent.part(detail)});
            }
            for (String detail : homeless) {
                out.parts.put(detail, new String[]{phone.part(detail), HOMELESS});
            }
            return out;
        }

        private static boolean sent(String[] part) {
            return !part[1].equals(NOT_SENT) && !part[1].equals(HOMELESS);
        }

        /** The details the user hasn't been told about yet that the server has no place for. Says so only once. */
        Set<String> homeless() {
            Set<String> out = new LinkedHashSet<>();
            for (Map.Entry<String, String[]> part : parts.entrySet()) {
                if (part.getValue()[1].equals(HOMELESS)) {
                    out.add(part.getKey());
                    part.getValue()[1] = NOT_SENT;
                }
            }
            return out;
        }

        /**
         * Whether it can have reached the server, judging by the version that is there now (null when
         * the item is gone). While that is the one it was meant to replace, it certainly hasn't.
         */
        boolean mayHaveArrived(String tag) {
            return tag == null || !deletion && !base.equals(Fingerprint.hash(tag));
        }

        /**
         * Looks for a detail in which the server now says exactly what was sent, which means that the
         * attempt did arrive. Then it was the last thing both sides agreed on, and whatever reads
         * differently by now was changed by somebody else afterwards.
         */
        boolean settle(Fingerprint synced, Fingerprint known, Fingerprint there) {
            boolean arrived = false;
            for (Map.Entry<String, String[]> part : parts.entrySet()) {
                String sent = part.getValue()[1];
                arrived |= sent(part.getValue()) && there.part(part.getKey()).equals(sent)
                        && !known.part(part.getKey()).equals(sent);
            }
            for (Map.Entry<String, String[]> part : arrived ? parts.entrySet()
                    : Collections.<Map.Entry<String, String[]>>emptySet()) {
                String sent = part.getValue()[1];
                String now = there.part(part.getKey());
                if (!sent(part.getValue())) {
                    // Nothing is said about the server here. But without it, a later edit of this detail
                    // couldn't be told from one that was there before.
                    synced.set(part.getKey(), part.getValue()[0]);
                } else if (now.equals(sent) || !now.equals(known.part(part.getKey()))) {
                    // A detail that reads as it did before may mean that somebody else only made one
                    // of the same changes. To be safe, it is sent again.
                    known.set(part.getKey(), sent);
                    synced.set(part.getKey(), part.getValue()[0]);
                }
            }
            return arrived;
        }

        /** In how many details the server's text isn't what was sent. */
        private int distance(Fingerprint there) {
            int out = 0;
            for (Map.Entry<String, String[]> part : parts.entrySet()) {
                out += !sent(part.getValue()) || there.part(part.getKey()).equals(part.getValue()[1]) ? 0 : 1;
            }
            return out;
        }

        /** All that was sent, for an attempt that created the item. */
        Fingerprint sent(int version) {
            return fingerprint(version, 1);
        }

        /** What the phone had when it was sent. */
        Fingerprint phone(int version) {
            return fingerprint(version, 0);
        }

        private Fingerprint fingerprint(int version, int side) {
            Fingerprint out = new Fingerprint(version);
            for (Map.Entry<String, String[]> part : parts.entrySet()) {
                if (side == 0 || sent(part.getValue())) {
                    out.set(part.getKey(), part.getValue()[side]);
                }
            }
            return out;
        }
    }

    /** Returns the attempt that is forgotten for it, or null. */
    Attempt add(Attempt attempt) {
        attempts.add(attempt);
        return attempts.size() > MAX_ATTEMPTS ? attempts.remove(0) : null;
    }

    /**
     * For a new item that turns out to be on the server already: the attempt that put it there,
     * which is the one most like it. Null when there was none.
     */
    Attempt creator(Fingerprint there) {
        Attempt best = null;
        for (Attempt attempt : attempts) {
            if (!attempt.deletion && (best == null || attempt.distance(there) <= best.distance(there))) {
                best = attempt;
            }
        }
        return best;
    }

    /** Whether nothing is tried until something changes. */
    boolean waitsForever(boolean readOnly) {
        return stuck.equals(STUCK_REFUSED) || stuck.equals(STUCK_READ_ONLY) && readOnly;
    }

    /** The History entries of all attempts. */
    Set<String> entries() {
        Set<String> out = new LinkedHashSet<>();
        for (Attempt attempt : attempts) {
            if (!attempt.entry.isEmpty()) {
                out.add(attempt.entry);
            }
        }
        return out;
    }

    /** Null for "no note at all", which is what an item has that is in step with the server. */
    static DavNote read(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        DavNote note = new DavNote();
        for (String line : text.split("\n")) {
            String[] words = line.split(" ", -1);
            try {
                if (words[0].equals("new")) {
                    note.fresh = true;
                } else if (words[0].equals("stuck")) {
                    note.stuck = words[1];
                } else if (words[0].equals("refused")) {
                    note.refusals = Integer.parseInt(words[1]);
                    note.since = Long.parseLong(words[2]);
                } else if (words[0].equals("deleting")) {
                    note.attempts.add(new Attempt(words[1], true, words[2]));
                } else if (words[0].equals("saving")) {
                    Attempt attempt = new Attempt(words[1], false, words[2]);
                    for (int i = 3; i + 2 < words.length; i += 3) {
                        attempt.parts.put(words[i], new String[]{words[i + 1], words[i + 2]});
                    }
                    note.attempts.add(attempt);
                }
            } catch (RuntimeException ignored) {
                // Without this line it is only less certain what has arrived. Then the user is asked.
            }
        }
        return note;
    }

    /** Never empty, so that a note without anything to say still says that something is on its way. */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder(fresh ? "new" : "sending");
        if (!stuck.isEmpty()) {
            out.append("\nstuck ").append(stuck);
        }
        if (refusals > 0) {
            out.append("\nrefused ").append(refusals).append(' ').append(since);
        }
        for (Attempt attempt : attempts) {
            out.append(attempt.deletion ? "\ndeleting " : "\nsaving ").append(attempt.entry).append(' ')
                    .append(attempt.base);
            for (Map.Entry<String, String[]> part : attempt.parts.entrySet()) {
                out.append(' ').append(part.getKey()).append(' ').append(part.getValue()[0]).append(' ')
                        .append(part.getValue()[1]);
            }
        }
        return out.toString();
    }
}
