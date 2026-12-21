package com.jpitsg.sysman;

import java.util.Set;

/**
 * Translates one kind of item, events or contacts, between the server's text and what the phone
 * keeps, and combines changes made on both sides.
 *
 * <p>A change is named by the detail it touches: "title", "phones", or "time@20261224T090000Z" for a
 * single occurrence of a series. Everything below works with sets of such names, so that a change
 * to one detail never carries the others along.
 *
 * @param <C> what the phone keeps of one item
 */
interface DavFormat<C> {
    /**
     * Thrown when a change can't be put into the server's text without touching something that
     * wasn't changed. It isn't sent then.
     */
    final class UnwritableException extends Exception {
        UnwritableException(String message) {
            super(message);
        }
    }

    /** The version of the translation. Fingerprints made by another one can't be compared. */
    int version();

    /** What the phone would show of the server's text. */
    C toPhone(String text) throws ContentLines.DamagedException;

    Fingerprint fingerprint(C content);

    /**
     * The details in which an item differs from an earlier state. Null when the two can't be compared.
     * A detail that is missing in {@code before} isn't known from then, and not reported.
     */
    Set<String> changes(Fingerprint before, C now);

    /**
     * Those of the changed details which the server doesn't have yet, and which can be sent at all.
     * Only the second counts when there is no {@code server}.
     */
    Set<String> unsaved(Set<String> details, C phone, C server);

    /**
     * Those of the details changed on the phone which can't be combined with what changed on the
     * server meanwhile, so that somebody has to choose.
     */
    Set<String> clashes(Set<String> details, Set<String> theirs, C phone, C server);

    /** Those of the details the user has been asked about which later edits have settled. */
    Set<String> answered(Set<String> details, Set<String> edits);

    /**
     * Puts some of the phone's details into the server's own text. Every line that doesn't belong
     * to them stays as it is, whether or not this app understands it.
     *
     * @param homeless receives those of the details that found no place in there, like a change to an
     *                 occurrence of a series that doesn't repeat any more
     */
    String merge(String text, C phone, Set<String> details, long now, Set<String> homeless)
            throws ContentLines.DamagedException, UnwritableException;

    /** The text of an item that exists on the phone only. */
    String create(C phone, String uid, long now, Set<String> homeless) throws UnwritableException;

    /** The same text under another ID, for bringing back something that was deleted. */
    String rename(String text, String uid) throws ContentLines.DamagedException;

    /**
     * An item as the phone has it, but with some details the way they are in another copy of it:
     * for bringing back what the user had, or what was there before.
     *
     * @param details as the other copy names them
     */
    C combine(C phone, C other, Set<String> details);

    /**
     * Those of the details in which that would change something. Other than in {@link #unsaved}, an
     * occurrence that isn't mentioned in the other copy counts: there, it is like all the others.
     */
    Set<String> differing(Set<String> details, C other, C phone);

    /**
     * Those of the details for which the phone has no place any more, like the title of an occurrence
     * after the series was made to end before it.
     */
    Set<String> missing(Set<String> details, C other, C phone);

    /**
     * What has to be taken over from an earlier copy to undo a change to some details, if it was more
     * than these. The details are named the way the earlier copy does.
     */
    Set<String> undoing(Set<String> details, C before, C phone);

    /**
     * What details are called once they have been taken over from another copy. An occurrence goes by
     * another name after its series was moved.
     */
    Set<String> named(Set<String> details, C other, C phone);

    /** Whether a change to this detail can simply stay on the phone where nothing may be sent. */
    boolean staysHere(String detail);

    /**
     * Those of them the user has set. They stay when something else is received, as long as the
     * server's new version has a place for them. Such a detail is one that differs from what was last
     * in step although nothing is waiting.
     *
     * @param shown what the phone has, without any changes that still have to be sent
     */
    Set<String> own(Fingerprint synced, C shown, C server);

    /** Whether the server changes this detail by itself, without anybody having edited the item. */
    boolean minor(String detail);

    /** Whether the phone has to fetch an item again after these details were sent. */
    boolean regroups(Set<String> details, C phone);

    /** Whether somebody else is told about changes by email. */
    boolean hasGuests(C content);

    /** Whether the owner has marked this text as confidential; others then see only part of it. */
    boolean confidential(String text) throws ContentLines.DamagedException;

    /** The ID all programs know an item by, or "". */
    String uid(C content);

    String title(C content);
}
