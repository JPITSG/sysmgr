package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.Context;
import android.content.SyncResult;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import javax.net.ssl.SSLException;

/**
 * One sync of one Android account: all calendars of a server account, or one address book. Started
 * by Android's own sync scheduling, and stopped by it.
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
    public void onProgress(int done, int total) {
        DavStateStore.setProgress(context, kind, total == 0 ? "Checking " + placeName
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
        onProgress(0, 0);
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
        account = DavAccounts.find(context, account.id);
        String error = null;
        for (final DavAccounts.Place place : account == null ? new ArrayList<DavAccounts.Place>() : account.places) {
            if (!place.kind.equals(kind) || !place.enabled || place.gone
                    || !calendars() && !place.androidName.equals(android.name)) {
                continue;
            }
            String token = "";
            for (DavClient.Collection collection : found) {
                token = collection.uri.equals(place.uri) ? collection.token : token;
            }
            placeName = place.name;
            onProgress(0, 0);
            try {
                syncPlace(account, place, token, result);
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

    private void syncPlace(DavAccounts.Account account, final DavAccounts.Place place, String token, SyncResult result)
            throws IOException {
        DavSyncEngine.Store store;
        if (calendars()) {
            DavCalendarStore calendar = new DavCalendarStore(context, android, place, ownerAddress(account, place));
            calendar.open();
            store = calendar;
        } else {
            DavContactStore contacts = new DavContactStore(context, android, place);
            contacts.open();
            store = contacts;
        }
        Set<String> approved = DavQuestions.approved(context, account.id, place.uri);
        DavSyncEngine.Result done = new DavSyncEngine(client, store, this).run(place.uri, kind, token,
                calendars() ? EventMapper.VERSION : ContactMapper.VERSION, approved, System.currentTimeMillis());
        result.stats.numInserts += done.added;
        result.stats.numUpdates += done.changed;
        result.stats.numDeletes += done.removed;
        if (!done.unchanged) {
            boolean asks = DavQuestions.update(context, account.id, place, done.held);
            DavNotifications.refresh(context, asks, false);
            report(place, store.state(), done);
        }
    }

    /** Counts only: what things are called stays out of the log. */
    private void report(DavAccounts.Place place, DavSyncEngine.State state, DavSyncEngine.Result done) {
        if (done.added + done.changed + done.removed + done.undone + done.left + done.held.size() > 0) {
            LogStore.append(context, "sync", (place.isCalendar() ? "Calendar" : "Address book") + " synced: "
                    + done.added + " new, " + done.changed + " changed, " + done.removed + " removed, "
                    + done.undone + " put back, " + done.left + " left for later, " + done.held.size()
                    + " waiting for an answer, " + done.unusable + " unusable");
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

    /** The address events of a calendar are organised from: its owner's, whoever that is. */
    private String ownerAddress(DavAccounts.Account account, final DavAccounts.Place place) throws IOException {
        if (!place.shared || place.owner.isEmpty()) {
            return account.address();
        }
        if (place.ownerAddress.isEmpty()) {
            Set<String> addresses = client.addressesOf(place.owner);
            if (!addresses.isEmpty()) {
                final String address = addresses.iterator().next();
                DavAccounts.change(context, account.id, new DavAccounts.Change() {
                    @Override
                    public void apply(DavAccounts.Account stored) {
                        DavAccounts.Place same = stored.place(place.uri);
                        if (same != null) {
                            same.ownerAddress = address;
                        }
                    }
                });
                return address;
            }
        }
        return place.ownerAddress;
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
