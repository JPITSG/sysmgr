package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.Context;
import android.content.SyncResult;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import javax.net.ssl.SSLException;

/**
 * One sync of one Android account: all calendars of a server account, or one address book. Started
 * by Android's own sync scheduling, also a while after something was changed on the phone, and
 * stopped by it.
 */
final class DavSyncRun implements DavSyncEngine.Progress {
    static final String WAITING_FOR_WIFI = "Waiting for Wi-Fi";
    private static final String USER_AGENT = "System Manager (Android)";

    private final Context context;
    private final Account android;
    private final String kind;
    private volatile boolean stopped;
    private volatile DavClient client;
    private String placeName = "";

    DavSyncRun(Context context, Account android, String kind) {
        this.context = context.getApplicationContext();
        this.android = android;
        this.kind = kind;
    }

    static DavClient client(String username, String password, Set<String> trustedHosts) {
        return new DavClient(new DavHttp(null, USER_AGENT, username, password, trustedHosts));
    }

    /** Called from another thread when Android wants the sync to end. */
    void stop() {
        stopped = true;
        DavClient current = client;
        if (current != null) {
            current.close();
        }
    }

    @Override
    public boolean stopped() {
        return stopped;
    }

    @Override
    public void onProgress(boolean sending, int done, int total) {
        DavStateStore.setProgress(context, kind, total == 0 ? "Checking " + placeName
                : sending ? "Sending to " + placeName + " · " + (done + 1) + " of " + total
                : "Syncing " + placeName + " · " + done + " of " + total);
    }

    void run(SyncResult result) {
        if (!DavAccounts.enabled(context)) {
            return;
        }
        DavAccounts.Account account = account();
        if (account == null || DavStateStore.signInNeeded(context, account.id) || !permitted(context, kind)) {
            return;
        }
        String blocked = networkProblem();
        if (blocked != null) {
            DavStateStore.setError(context, account.id, kind, blocked);
            // Android then tries again by itself, less and less often.
            result.stats.numIoExceptions++;
            return;
        }
        placeName = calendars() ? "your calendars" : "your contacts";
        onProgress(false, 0, 0);
        client = client(account.username, DavSecretStore.password(context, account.id), account.trustedHosts);
        try {
            sync(account, result);
        } catch (DavException e) {
            failed(account, e, result);
        } catch (IOException | RuntimeException e) {
            LogStore.append(context, "sync", "Sync failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            DavStateStore.setError(context, account.id, kind, "Something went wrong on this phone. Trying again later");
            result.stats.numIoExceptions++;
        } finally {
            client.close();
            DavStateStore.setProgress(context, kind, "");
        }
    }

    private void failed(DavAccounts.Account account, DavException e, SyncResult result) {
        if (stopped) {
            return;
        }
        LogStore.append(context, "sync", "Sync stopped: " + e.getMessage());
        if (e.kind == DavException.SIGN_IN) {
            // Asking again with the same password would only get the phone slowed down, then blocked.
            result.stats.numAuthExceptions++;
            DavStateStore.setSignInNeeded(context, account.id, true);
            DavNotifications.refresh(context, false, true);
            return;
        }
        DavStateStore.setError(context, account.id, kind, shown(e));
        if (e.kind == DavException.TEMPORARY) {
            result.stats.numIoExceptions++;
        } else {
            result.stats.numParseExceptions++;
        }
    }

    /** An error in words that help the person reading them. The log has the exact ones. */
    static String shown(DavException e) {
        if (e.kind == DavException.SIGN_IN) {
            return "The server refused the username or password";
        }
        if (e.kind == DavException.OTHER_HOST) {
            return "The server sends this phone on to " + e.host + ". Add the account again with that address";
        }
        if (e.kind == DavException.TEMPORARY && e.status == 0) {
            return e.untrusted() ? "The server's certificate isn't trusted by this phone"
                    : e.getCause() instanceof SSLException ? "No secure connection to the server"
                    : "The server can't be reached right now";
        }
        if (e.status == 507) {
            return "The server is full";
        }
        if (e.kind == DavException.TEMPORARY) {
            return "The server is busy or in maintenance (" + e.status + ")";
        }
        if (e.status > 0 && e.status < 400) {
            // Reached something, and it was content with itself, but it doesn't speak the language.
            return "The answer didn't come from a calendar server. A Wi-Fi sign-in page can cause that";
        }
        if (e.kind == DavException.NOT_FOUND && e.status > 0) {
            return "The server can't find this any more (" + e.status + ")";
        }
        return e.status > 0 && e.status != 401 ? "The server answered with an error (" + e.status + ")" : e.getMessage();
    }

    private void sync(DavAccounts.Account account, SyncResult result) throws IOException {
        List<DavClient.Collection> found = new ArrayList<>();
        for (String home : calendars() ? account.calendarHomes : account.contactHomes) {
            found.addAll(client.collections(home, kind, account.principal));
        }
        DavAccounts.merge(context, account.id, kind, found, false);
        if (calendars()) {
            lookUpAddresses(account.id);
        }
        account = DavAccounts.find(context, account.id);
        if (account != null && calendars()) {
            settleMoves(account);
        }
        String error = null;
        for (DavAccounts.Place listed : account == null ? new ArrayList<DavAccounts.Place>() : account.places) {
            // As it is now: it may have been switched off while another one was being synced.
            DavAccounts.Account current = DavAccounts.find(context, account.id);
            DavAccounts.Place place = current == null ? null : current.place(listed.uri);
            if (place == null || !place.kind.equals(kind) || !place.enabled || place.gone
                    || !calendars() && !place.androidName.equals(android.name)) {
                continue;
            }
            placeName = place.name;
            onProgress(false, 0, 0);
            try {
                DavException trouble = syncPlace(current, place, found, result);
                if (trouble != null) {
                    LogStore.append(context, "sync", "Sending failed: " + trouble.getMessage());
                    error = error == null ? place.name + ": " + shown(trouble) : error;
                    result.stats.numIoExceptions++;
                }
            } catch (DavException e) {
                // No connection and a refused password concern everything; the rest only this one.
                if (stopped || e.kind == DavException.SIGN_IN || e.kind == DavException.TEMPORARY && e.status == 0) {
                    throw e;
                }
                LogStore.append(context, "sync", "One " + (calendars() ? "calendar" : "address book") + " failed: "
                        + e.getMessage());
                error = error == null ? place.name + ": " + shown(e) : error;
                if (e.kind == DavException.TEMPORARY) {
                    result.stats.numIoExceptions++;
                }
            } catch (RuntimeException e) {
                LogStore.append(context, "sync", "One " + (calendars() ? "calendar" : "address book") + " failed: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                error = error == null ? place.name + ": something went wrong on this phone" : error;
                result.stats.numIoExceptions++;
            }
        }
        if (account != null) {
            if (error == null) {
                DavStateStore.setSuccess(context, account.id, kind);
            } else {
                DavStateStore.setError(context, account.id, kind, error);
            }
        }
    }

    /**
     * Before any calendar is synced: what an app has moved from one calendar to another is moved on the
     * server, too. Either of them would otherwise take it for deleted there. Where the server doesn't
     * move it, it is deleted in the one and new in the other, or it goes back.
     */
    private void settleMoves(DavAccounts.Account account) throws DavException {
        Map<String, DavAccounts.Place> homes = new HashMap<>();
        for (DavAccounts.Place place : account.places) {
            if (place.isCalendar() && place.enabled && !place.gone) {
                homes.put(place.uri, place);
            }
        }
        int[] counts = new int[3];
        for (DavAccounts.Place place : homes.values()) {
            DavCalendarStore store = (DavCalendarStore) DavStore.of(context, account, place);
            try {
                for (DavCalendarStore.Moved moved : store.moved(homes)) {
                    settleMove(account, homes, place, store, moved, counts);
                }
            } catch (DavException e) {
                if (e.kind == DavException.SIGN_IN || e.kind == DavException.TEMPORARY) {
                    throw e;
                }
                LogStore.append(context, "sync", "An event moved to another calendar can't be sorted out: "
                        + e.getMessage());
            } catch (IOException | RuntimeException e) {
                // It stays out of both calendars' syncs until then.
                LogStore.append(context, "sync", "An event moved to another calendar can't be sorted out: "
                        + e.getClass().getSimpleName());
            }
        }
        if (counts[0] + counts[1] + counts[2] > 0) {
            LogStore.append(context, "sync", "Moved to another calendar on this phone: " + counts[0]
                    + " moved on the server, " + counts[1] + " made anew, " + counts[2] + " back in their own");
        }
    }

    private void settleMove(DavAccounts.Account account, Map<String, DavAccounts.Place> homes,
                            DavAccounts.Place place, DavCalendarStore store, DavCalendarStore.Moved moved,
                            int[] counts) throws IOException {
        int why = moved.why;
        if (moved.homeId < 0 || moved.copy) {
            store.adopt(moved);
            counts[1]++;
            return;
        }
        if (moved.deleted) {
            // Deleted since then: its own calendar sends that.
            store.moveBack(moved);
            return;
        }
        if (why == 0) {
            int outcome = client.move(moved.home, moved.file, place.uri, true);
            if (outcome != DavClient.NOT_MOVED) {
                // When it is gone from the server altogether, the sync goes by what was changed here.
                store.arrived(moved);
                counts[0]++;
                return;
            }
            if (!moved.guests) {
                store.replace(moved);
                counts[1]++;
                return;
            }
            why = DavText.MOVE_GUESTS;
        }
        store.moveBack(moved);
        counts[2]++;
        DavDesk<EventMapper.Unit> desk = new DavDesk<>(context, account.id, homes.get(moved.home), store.format());
        desk.notMoved(moved.file, moved.content, place.name, why);
        DavNotifications.tell(context, desk.notices);
    }

    /** Returns what went wrong while sending, if receiving worked all the same. */
    private <C> DavException syncPlace(DavAccounts.Account account, DavAccounts.Place place,
                                       List<DavClient.Collection> found, SyncResult result) throws IOException {
        String token = "";
        List<String> others = new ArrayList<>();
        for (DavClient.Collection collection : found) {
            if (collection.uri.equals(place.uri)) {
                token = collection.token;
            } else {
                others.add(collection.uri);
            }
        }
        @SuppressWarnings("unchecked")
        DavStore<C> store = (DavStore<C>) DavStore.of(context, account, place);
        store.open();
        DavDesk<C> desk = new DavDesk<>(context, account.id, place, store.format());
        DavQuestions.Plan plan = DavQuestions.plan(context, account.id, place.uri);
        try {
            DavSyncEngine.Result done = new DavSyncEngine<>(client.collection(place.uri, kind, others), store, desk,
                    store.format(), this, place.readOnly, place.shared)
                    .run(token, plan.decisions, System.currentTimeMillis());
            if (!done.heldDeletions.isEmpty()) {
                // The user may have brought some of them back while this was going on.
                Set<String> deleted = new HashSet<>();
                for (DavSyncEngine.Waiting item : store.waiting()) {
                    if (item.deleted) {
                        deleted.add(item.file);
                    }
                }
                done.heldDeletions.retainAll(deleted);
            }
            desk.settleQuestions(store);
            desk.asks |= DavQuestions.finish(context, account.id, place, plan, done);
            result.stats.numInserts += done.added;
            result.stats.numUpdates += done.changed;
            result.stats.numDeletes += done.removed;
            if (done.refused > 0) {
                // Android then tries again by itself, so that it doesn't take days until it is clear.
                result.stats.numIoExceptions++;
            }
            report(place, store.state(), done);
            return done.trouble;
        } finally {
            try {
                desk.flush();
            } catch (IOException e) {
                LogStore.append(context, "sync", "The sync history can't be saved: " + e.getMessage());
            }
            DavNotifications.refresh(context, desk.asks, false);
            DavNotifications.tell(context, desk.notices);
        }
    }

    /** Counts only: what things are called stays out of the log. */
    private void report(DavAccounts.Place place, DavSyncEngine.State state, DavSyncEngine.Result done) {
        int held = done.held.size() + done.heldDeletions.size();
        if (done.added + done.changed + done.removed + done.refused + done.notSent + held > 0 || done.sent()) {
            LogStore.append(context, "sync", (place.isCalendar() ? "Calendar" : "Address book") + " synced: here "
                    + done.added + " new, " + done.changed + " changed, " + done.removed + " removed; on the server "
                    + done.created + " new, " + done.edited + " changed, " + done.deleted + " deleted, "
                    + done.restored + " restored; "
                    + done.refused + " to be tried again, " + done.notSent + " given up, " + held
                    + " waiting for an answer, " + done.unusable + " unusable");
        }
        for (String line : done.log) {
            LogStore.append(context, "sync", line);
        }
        if (done.added + done.changed > 0 && !state.problems.isEmpty()) {
            Map<String, Integer> counts = new TreeMap<>();
            for (String problems : state.problems.values()) {
                for (String problem : problems.split(", ")) {
                    Integer count = counts.get(problem);
                    counts.put(problem, count == null ? 1 : count + 1);
                }
            }
            LogStore.append(context, "sync", "Self-check found differences in " + state.problems.size() + " "
                    + (place.isCalendar() ? "events" : "contacts") + ": " + counts);
        }
    }

    /**
     * Finds out which addresses the events of each calendar are organised from. Once a day, because
     * people change their profile, and every time where there is none yet: without one, nobody can be
     * invited.
     */
    private void lookUpAddresses(String accountId) throws IOException {
        DavAccounts.Account account = DavAccounts.find(context, accountId);
        if (account == null) {
            return;
        }
        final long now = System.currentTimeMillis();
        boolean old = Math.abs(now - account.addressesAt) >= DavSyncEngine.DAY_MILLIS;
        Set<String> people = new LinkedHashSet<>();
        if (old || account.addresses.isEmpty()) {
            people.add(account.principal);
        }
        for (DavAccounts.Place place : account.places) {
            if (place.isCalendar() && place.enabled && !place.gone && place.shared
                    && (old || place.ownerAddress.isEmpty())) {
                people.add(place.owner);
            }
        }
        people.remove("");
        final Map<String, Set<String>> found = new HashMap<>();
        for (String principal : people) {
            try {
                Set<String> addresses = client.addressesOf(principal);
                if (!addresses.isEmpty()) {
                    found.put(principal, addresses);
                }
            } catch (DavException e) {
                if (e.kind == DavException.SIGN_IN || e.status == 0) {
                    throw e;
                }
                // Everything else works without it.
            }
        }
        if (people.isEmpty()) {
            return;
        }
        DavAccounts.change(context, accountId, new DavAccounts.Change() {
            @Override
            public void apply(DavAccounts.Account stored) {
                stored.addressesAt = now;
                if (found.containsKey(stored.principal)) {
                    stored.addresses.clear();
                    stored.addresses.addAll(found.get(stored.principal));
                }
                for (DavAccounts.Place place : stored.places) {
                    if (found.containsKey(place.owner)) {
                        place.ownerAddress = found.get(place.owner).iterator().next();
                    }
                }
            }
        });
    }

    private boolean calendars() {
        return DavClient.KIND_CALENDAR.equals(kind);
    }

    private DavAccounts.Account account() {
        for (DavAccounts.Account account : DavAccounts.read(context)) {
            if (calendars() && account.androidName.equals(android.name)) {
                return account;
            }
            for (DavAccounts.Place place : account.places) {
                if (!calendars() && place.enabled && place.androidName.equals(android.name)) {
                    return account;
                }
            }
        }
        return null;
    }

    static boolean permitted(Context context, String kind) {
        return DavClient.KIND_CALENDAR.equals(kind) ? PermissionState.hasCalendar(context)
                : PermissionState.hasContacts(context);
    }

    /** Why no sync can run on the current connection, or null. */
    private String networkProblem() {
        ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkCapabilities network = manager == null || manager.getActiveNetwork() == null ? null
                : manager.getNetworkCapabilities(manager.getActiveNetwork());
        if (network == null) {
            return "No connection";
        }
        boolean wifi = network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        return DavAccounts.wifiOnly(context) && !wifi ? WAITING_FOR_WIFI : null;
    }

    static Set<String> hosts(String... hosts) {
        return new LinkedHashSet<>(Arrays.asList(hosts));
    }
}
