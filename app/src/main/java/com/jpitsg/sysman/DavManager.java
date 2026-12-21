package com.jpitsg.sysman;

import android.Manifest;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.PeriodicSync;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Calendars;
import android.provider.ContactsContract;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Calendar &amp; Contacts as the page sees it: turning things on and off, syncing now, removing an
 * account, and the numbers to show. Keeps Android's accounts and sync schedule in line with what is
 * switched on here.
 */
final class DavManager {
    static final String STATE_OFF = "OFF";
    static final String STATE_ACTIVE = "ACTIVE";
    static final String STATE_SYNCING = "SYNCING";
    static final String STATE_WAITING = "WAITING";
    static final String STATE_SIGN_IN = "SIGN IN";
    static final String STATE_NEEDS_YOU = "NEEDS YOU";

    private static final String DAVX5_PACKAGE = "at.bitfire.davdroid";

    /** Everything that touches Android's accounts or storage runs here, one thing after the other. */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "CalendarContacts");
            thread.setDaemon(true);
            return thread;
        }
    });

    interface Done<T> {
        /** On the main thread. */
        void onDone(T result);
    }

    /** One item in which the self-check found something. */
    static final class Problem {
        final String title;
        final String details;

        Problem(String title, String details) {
            this.title = title;
            this.details = details;
        }
    }

    /** What the page shows. Put together off the main thread. */
    static final class Overview {
        List<DavAccounts.Account> accounts = new ArrayList<>();
        /** Events or contacts on the phone, by address of the calendar or address book. */
        final Map<String, Integer> counts = new HashMap<>();
        int events;
        int contacts;
        int unusable;
        /** Changed on this phone and about to be sent. */
        int waiting;
        /** Changed on this phone and given up on. They stay here only. */
        int stuck;
        /** Whether anything has been compared yet, so that "no differences" means something. */
        boolean checked;
        final List<Problem> problems = new ArrayList<>();
        /** Android accounts of this app that no longer belong to anything. */
        final List<Account> leftovers = new ArrayList<>();
        List<DavQuestions.Question> questions = new ArrayList<>();
        List<DavHistoryStore.Entry> history = new ArrayList<>();
    }

    private DavManager() {
    }

    static void onWorker(final Context context, final String what, final Runnable task) {
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    LogStore.append(context, "sync", what + " failed: " + e.getClass().getSimpleName() + ": "
                            + e.getMessage());
                }
            }
        });
    }

    private static <T> void deliver(final Done<T> done, final T result) {
        if (done != null) {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    done.onDone(result);
                }
            });
        }
    }

    // ------------------------------------------------------------
    //  Status
    // ------------------------------------------------------------

    /** One of the STATE_ words. Reads only what is saved, so it is fine on the main thread. */
    static String state(Context context) {
        if (!DavAccounts.enabled(context)) {
            return STATE_OFF;
        }
        boolean error = false;
        for (DavAccounts.Account account : DavAccounts.read(context)) {
            if (DavStateStore.signInNeeded(context, account.id)) {
                return STATE_SIGN_IN;
            }
            error |= !error(context, account).isEmpty();
        }
        if (!DavQuestions.open(context).isEmpty()) {
            return STATE_NEEDS_YOU;
        }
        if (!DavStateStore.progress().isEmpty()) {
            return STATE_SYNCING;
        }
        return error || blocked(context) != null || !ContentResolver.getMasterSyncAutomatically()
                ? STATE_WAITING : STATE_ACTIVE;
    }

    /** Why the last sync of an account didn't work, or "". */
    static String error(Context context, DavAccounts.Account account) {
        String calendars = account.wantsCalendars()
                ? DavStateStore.error(context, account.id, DavClient.KIND_CALENDAR) : "";
        return !calendars.isEmpty() || !account.wantsContacts() ? calendars
                : DavStateStore.error(context, account.id, DavClient.KIND_CONTACTS);
    }

    /** The last time an account was fully in step, 0 when it never was. */
    static long lastSync(Context context, DavAccounts.Account account) {
        long calendars = DavStateStore.lastSuccess(context, account.id, DavClient.KIND_CALENDAR);
        long contacts = DavStateStore.lastSuccess(context, account.id, DavClient.KIND_CONTACTS);
        return !account.wantsContacts() ? calendars : !account.wantsCalendars() ? contacts
                : Math.min(calendars, contacts);
    }

    /** What keeps everything from syncing in the background, as a clause after "isn't ready: ". */
    static String blocked(Context context) {
        boolean calendars = false;
        boolean contacts = false;
        List<DavAccounts.Account> accounts = DavAccounts.read(context);
        for (DavAccounts.Account account : accounts) {
            calendars |= account.wantsCalendars();
            contacts |= account.wantsContacts();
        }
        if (accounts.isEmpty()) {
            return "add an account first";
        }
        if (!calendars && !contacts) {
            return "choose a calendar or address book first";
        }
        if (missingAccess(context).length > 0) {
            return calendars && contacts ? "allow calendar and contacts access first"
                    : calendars ? "allow calendar access first" : "allow contacts access first";
        }
        return null;
    }

    /** The permissions that what is switched on needs and doesn't have. */
    static String[] missingAccess(Context context) {
        boolean calendars = false;
        boolean contacts = false;
        for (DavAccounts.Account account : DavAccounts.read(context)) {
            calendars |= account.wantsCalendars();
            contacts |= account.wantsContacts();
        }
        List<String> missing = new ArrayList<>();
        if (calendars && !PermissionState.hasCalendar(context)) {
            missing.add(Manifest.permission.READ_CALENDAR);
            missing.add(Manifest.permission.WRITE_CALENDAR);
        }
        if (contacts && !PermissionState.hasContacts(context)) {
            missing.add(Manifest.permission.READ_CONTACTS);
            missing.add(Manifest.permission.WRITE_CONTACTS);
        }
        return missing.toArray(new String[0]);
    }

    static boolean davx5Installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(DAVX5_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static void load(final Context context, final Done<Overview> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Loading the sync page", new Runnable() {
            @Override
            public void run() {
                Overview overview = new Overview();
                try {
                    fill(app, overview);
                } catch (IOException | RuntimeException e) {
                    LogStore.append(app, "sync", "The numbers can't be read: " + e.getMessage());
                }
                deliver(done, overview);
            }
        });
    }

    private static void fill(Context context, Overview overview) throws IOException {
        overview.accounts = DavAccounts.read(context);
        overview.questions = DavQuestions.open(context);
        overview.history = DavHistoryStore.read(context);
        for (DavAccounts.Account account : overview.accounts) {
            for (DavAccounts.Place place : account.places) {
                if (!place.enabled || !DavSyncRun.permitted(context, place.kind)) {
                    continue;
                }
                DavStore<?> store = DavStore.of(context, account, place);
                DavSyncEngine.State state = store.state();
                int count = store.count();
                overview.events += place.isCalendar() ? count : 0;
                overview.contacts += place.isCalendar() ? 0 : count;
                overview.counts.put(place.uri, count);
                overview.unusable += state.unusable.size();
                overview.checked |= state.comparedAt > 0 && count > 0;
                for (Map.Entry<String, String> problem : state.problems.entrySet()) {
                    overview.problems.add(new Problem(store.title(problem.getKey()), problem.getValue()));
                }
                for (DavSyncEngine.Waiting item : unsent(store)) {
                    overview.waiting += item.stuck(place.readOnly) ? 0 : 1;
                    overview.stuck += item.stuck(place.readOnly) ? 1 : 0;
                }
            }
        }
        Set<Account> wanted = wanted(overview.accounts).keySet();
        for (Account account : androidAccounts(context)) {
            if (!wanted.contains(account)) {
                overview.leftovers.add(account);
            }
        }
    }

    /** What would be lost if the copy on this phone went now. */
    private static List<DavSyncEngine.Waiting> unsent(DavStore<?> store) throws IOException {
        List<DavSyncEngine.Waiting> out = new ArrayList<>();
        for (DavSyncEngine.Waiting item : store.waiting()) {
            if (!item.deleted || !item.fresh()) {
                out.add(item);
            }
        }
        return out;
    }

    /**
     * Counts the changes that haven't reached the server: in one calendar or address book, in an
     * account when {@code placeUri} is null, or in all when {@code accountId} is null, too.
     */
    static void countUnsent(Context context, final String accountId, final String placeUri,
                            final Done<Integer> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Counting changes", new Runnable() {
            @Override
            public void run() {
                int count = 0;
                try {
                    for (DavAccounts.Account account : DavAccounts.read(app)) {
                        for (DavAccounts.Place place : account.places) {
                            if (place.enabled && (accountId == null || account.id.equals(accountId))
                                    && (placeUri == null || place.uri.equals(placeUri))
                                    && DavSyncRun.permitted(app, place.kind)) {
                                count += unsent(DavStore.of(app, account, place)).size();
                            }
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    LogStore.append(app, "sync", "Changes can't be counted: " + e.getClass().getSimpleName());
                }
                deliver(done, count);
            }
        });
    }

    /** Whether an account that belongs to nothing any more holds changes that were never sent. */
    static void hasUnsent(Context context, final Account leftover, final Done<Boolean> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Looking for changes", new Runnable() {
            @Override
            public void run() {
                boolean any = false;
                try {
                    any = permitted(app, leftover) && (DavAccounts.TYPE_CALENDARS.equals(leftover.type)
                            ? DavCalendarStore.unsent(app.getContentResolver(), leftover)
                            : DavContactStore.unsent(app.getContentResolver(), leftover));
                } catch (RuntimeException e) {
                    LogStore.append(app, "sync", "Changes can't be counted: " + e.getClass().getSimpleName());
                }
                deliver(done, any);
            }
        });
    }

    // ------------------------------------------------------------
    //  Questions and History
    // ------------------------------------------------------------

    /** Puts a question into words. Delivers null when it has settled itself. */
    static void prepare(Context context, final DavQuestions.Question question,
                        final Done<DavPrompts.Prompt> done) {
        prepare(context, question, null, done);
    }

    /** The same for the button of an entry in History. */
    static void prepare(Context context, final DavHistoryStore.Entry entry, final Done<DavPrompts.Prompt> done) {
        prepare(context, null, entry, done);
    }

    private static void prepare(Context context, final DavQuestions.Question question,
                                final DavHistoryStore.Entry entry, final Done<DavPrompts.Prompt> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Asking", new Runnable() {
            @Override
            public void run() {
                DavPrompts.Prompt prompt;
                try {
                    prompt = question != null ? DavPrompts.of(app, question) : DavPrompts.of(app, entry);
                } catch (IOException | RuntimeException e) {
                    LogStore.append(app, "sync", "A question can't be prepared: " + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
                    prompt = new DavPrompts.Prompt("That didn't work",
                            "The calendar or contacts on this phone can't be read right now.");
                }
                DavNotifications.refresh(app, false, false);
                deliver(done, prompt);
            }
        });
    }

    /** Carries out what the user has chosen. Delivers what they have to know, or "". */
    static void choose(Context context, final DavPrompts.Choice choice, final Done<String> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Carrying out a decision", new Runnable() {
            @Override
            public void run() {
                String problem;
                try {
                    problem = choice.carryOut(app);
                } catch (IOException | RuntimeException e) {
                    LogStore.append(app, "sync", "A decision can't be carried out: " + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
                    problem = "That didn't work. Nothing was changed on the server.";
                }
                DavNotifications.refresh(app, false, false);
                DavStateStore.changed(app);
                syncNow(app, choice.accountId);
                deliver(done, problem);
            }
        });
    }

    /** What the saved copy of an entry says. */
    static void describe(Context context, final DavHistoryStore.Entry entry, final Done<String> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Reading a copy", new Runnable() {
            @Override
            public void run() {
                String text = "";
                try {
                    text = DavPrompts.describe(app, entry);
                } catch (RuntimeException e) {
                    LogStore.append(app, "sync", "A saved copy can't be shown: " + e.getClass().getSimpleName());
                }
                deliver(done, text);
            }
        });
    }

    /**
     * Ends what is still open about a calendar or address book that isn't synced any more, or about a
     * whole account when {@code placeUri} is null. What the user had changed stays in History.
     */
    private static void close(Context context, String accountId, String placeUri) {
        for (DavQuestions.Question question : DavQuestions.in(context, accountId, placeUri)) {
            if (question.single()) {
                try {
                    DavDesk.putAway(context, question, question.type.equals(DavQuestions.CLASH)
                            ? "Changed in two places. Your version is saved here"
                            : "Deleted on the server. Your version is saved here");
                } catch (IOException e) {
                    LogStore.append(context, "sync", "A version couldn't be moved to History: " + e.getMessage());
                }
            }
        }
        DavQuestions.remove(context, accountId, placeUri);
        DavHistoryStore.close(context, accountId, placeUri);
    }

    // ------------------------------------------------------------
    //  Android's accounts and schedule
    // ------------------------------------------------------------

    static Account android(DavAccounts.Account account, DavAccounts.Place place) {
        return place.isCalendar() ? new Account(account.androidName, DavAccounts.TYPE_CALENDARS)
                : new Account(place.androidName, DavAccounts.TYPE_CONTACTS);
    }

    /** The Android accounts there should be, with the server account each belongs to. */
    private static Map<Account, DavAccounts.Account> wanted(List<DavAccounts.Account> accounts) {
        Map<Account, DavAccounts.Account> out = new LinkedHashMap<>();
        for (DavAccounts.Account account : accounts) {
            for (DavAccounts.Place place : account.places) {
                if (place.enabled) {
                    out.put(android(account, place), account);
                }
            }
        }
        return out;
    }

    private static List<Account> androidAccounts(Context context) {
        List<Account> out = new ArrayList<>();
        AccountManager manager = AccountManager.get(context);
        for (String type : new String[]{DavAccounts.TYPE_CALENDARS, DavAccounts.TYPE_CONTACTS}) {
            for (Account account : manager.getAccountsByType(type)) {
                out.add(account);
            }
        }
        return out;
    }

    private static String authority(Account account) {
        return DavAccounts.TYPE_CALENDARS.equals(account.type) ? CalendarContract.AUTHORITY
                : ContactsContract.AUTHORITY;
    }

    /**
     * Creates the Android accounts that are missing and sets when they sync. They can be missing
     * after a restore, after the phone was started in safe mode, or when someone removed them in
     * Android's settings; what they held is then downloaded again.
     */
    static void sync(final Context context, final String reason) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Setting up sync (" + reason + ")", new Runnable() {
            @Override
            public void run() {
                apply(app, reason);
            }
        });
    }

    /** Back from Android's settings, where accounts and permissions can be taken away and given. */
    static void checkOnResume(Context context) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Checking the accounts", new Runnable() {
            @Override
            public void run() {
                List<Account> present = androidAccounts(app);
                boolean on = DavAccounts.enabled(app);
                for (Account account : wanted(DavAccounts.read(app)).keySet()) {
                    if (present.contains(account) ? ContentResolver.getSyncAutomatically(account, authority(account))
                            != (on && permitted(app, account)) : on) {
                        apply(app, "changed in Android's settings");
                        return;
                    }
                }
            }
        });
    }

    private static boolean permitted(Context context, Account account) {
        return DavSyncRun.permitted(context, DavAccounts.TYPE_CALENDARS.equals(account.type)
                ? DavClient.KIND_CALENDAR : DavClient.KIND_CONTACTS);
    }

    private static void apply(Context context, String reason) {
        AccountManager manager = AccountManager.get(context);
        List<Account> present = androidAccounts(context);
        boolean on = DavAccounts.enabled(context);
        long seconds = DavAccounts.intervalMinutes(context) * 60L;
        for (Map.Entry<Account, DavAccounts.Account> entry : wanted(DavAccounts.read(context)).entrySet()) {
            Account account = entry.getKey();
            String authority = authority(account);
            boolean created = false;
            if (!present.contains(account)) {
                if (!on) {
                    continue;
                }
                created = manager.addAccountExplicitly(account, null, null);
                LogStore.append(context, "sync", created ? "Android account created (" + reason + ")"
                        : "Android refused to create an account");
                if (!created) {
                    continue;
                }
            }
            ContentResolver.setIsSyncable(account, authority, 1);
            boolean run = on && permitted(context, account);
            if (ContentResolver.getSyncAutomatically(account, authority) != run) {
                ContentResolver.setSyncAutomatically(account, authority, run);
            }
            schedule(account, authority, run ? seconds : 0L);
            if (!run) {
                ContentResolver.cancelSync(account, authority);
            } else if (created) {
                request(account, authority);
            }
        }
        for (DavQuestions.Question question : DavQuestions.all(context)) {
            // Left from before a restore brought other accounts.
            DavAccounts.Account account = DavAccounts.find(context, question.accountId);
            DavAccounts.Place place = account == null ? null : account.place(question.placeUri);
            if (place == null || !place.enabled) {
                close(context, question.accountId, question.placeUri);
            }
        }
        for (DavAccounts.Account account : DavAccounts.read(context)) {
            if (account.wantsCalendars() && PermissionState.hasCalendar(context)) {
                tidyCalendars(context, account);
            }
        }
        DavNotifications.refresh(context, false, false);
        DavStateStore.changed(context);
    }

    /**
     * Takes away the copies of calendars that are switched off. A restore can leave some behind, and
     * apps would go on changing them although nobody sends that any more. One that holds changes which
     * were never sent is switched on again instead.
     */
    private static void tidyCalendars(Context context, DavAccounts.Account account) {
        for (final String uri : calendarsOnPhone(context, account)) {
            DavAccounts.Place place = account.place(uri);
            if (place != null && place.enabled) {
                continue;
            }
            DavAccounts.Place copy = place == null ? new DavAccounts.Place() : place;
            copy.uri = uri;
            try {
                if (unsent(DavStore.of(context, account, copy)).isEmpty()) {
                    DavCalendarStore.delete(context.getContentResolver(), android(account, copy), uri);
                } else if (place != null) {
                    DavAccounts.change(context, account.id, new DavAccounts.Change() {
                        @Override
                        public void apply(DavAccounts.Account stored) {
                            DavAccounts.Place same = stored.place(uri);
                            if (same != null) {
                                same.enabled = true;
                            }
                        }
                    });
                }
            } catch (IOException e) {
                LogStore.append(context, "sync", "A calendar can't be tidied up: " + e.getMessage());
            }
        }
    }

    /** The addresses of the calendars an account has on this phone, switched on or not. */
    private static List<String> calendarsOnPhone(Context context, DavAccounts.Account account) {
        Account android = new Account(account.androidName, DavAccounts.TYPE_CALENDARS);
        List<String> out = new ArrayList<>();
        try (Cursor cursor = context.getContentResolver().query(
                DavStore.asSyncAdapter(Calendars.CONTENT_URI, android), new String[]{Calendars._SYNC_ID},
                Calendars.ACCOUNT_NAME + "=? AND " + Calendars.ACCOUNT_TYPE + "=?",
                new String[]{android.name, android.type}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                if (!cursor.isNull(0)) {
                    out.add(cursor.getString(0));
                }
            }
        }
        return out;
    }

    private static void schedule(Account account, String authority, long seconds) {
        boolean right = false;
        for (PeriodicSync sync : ContentResolver.getPeriodicSyncs(account, authority)) {
            right |= sync.period == seconds;
            if (sync.period != seconds) {
                ContentResolver.removePeriodicSync(account, authority, sync.extras);
            }
        }
        if (!right && seconds > 0) {
            ContentResolver.addPeriodicSync(account, authority, Bundle.EMPTY, seconds);
        }
    }

    private static void request(Account account, String authority) {
        Bundle extras = new Bundle();
        // As asked for by hand: also when Android's own auto-sync is off, and without waiting.
        extras.putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true);
        extras.putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true);
        ContentResolver.requestSync(account, authority, extras);
    }

    /** Syncs everything of one account now, or of all when {@code accountId} is null. */
    static void syncNow(final Context context, final String accountId) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Sync Now", new Runnable() {
            @Override
            public void run() {
                apply(app, "sync now");
                for (Map.Entry<Account, DavAccounts.Account> entry : wanted(DavAccounts.read(app)).entrySet()) {
                    if (accountId == null || entry.getValue().id.equals(accountId)) {
                        request(entry.getKey(), authority(entry.getKey()));
                    }
                }
            }
        });
    }

    static void setEnabled(Context context, boolean enabled) {
        DavAccounts.setEnabled(context, enabled);
        if (enabled) {
            syncNow(context, null);
        } else {
            sync(context, "switched off");
        }
    }

    // ------------------------------------------------------------
    //  Accounts and calendars
    // ------------------------------------------------------------

    /**
     * Switches one calendar or address book on or off. Off removes its copy from the phone, along with
     * any changes that haven't been sent; see {@link #countUnsent}.
     */
    static void setPlaceEnabled(final Context context, final String accountId, final String placeUri,
                                final boolean enabled) {
        final Context app = context.getApplicationContext();
        // At once, so that the page never shows the old choice again; the copies follow.
        DavAccounts.change(app, accountId, new DavAccounts.Change() {
            @Override
            public void apply(DavAccounts.Account account) {
                DavAccounts.Place place = account.place(placeUri);
                if (place != null) {
                    place.enabled = enabled;
                }
            }
        });
        onWorker(app, "Switching a calendar", new Runnable() {
            @Override
            public void run() {
                if (!enabled) {
                    close(app, accountId, placeUri);
                    removeUnwantedCopies(app, accountId);
                    DavAccounts.change(app, accountId, new DavAccounts.Change() {
                        @Override
                        public void apply(DavAccounts.Account account) {
                            DavAccounts.Place place = account.place(placeUri);
                            if (place != null && place.gone && !place.enabled) {
                                account.places.remove(place);
                            }
                        }
                    });
                }
                apply(app, enabled ? "calendar switched on" : "calendar switched off");
                DavAccounts.Account account = DavAccounts.find(app, accountId);
                DavAccounts.Place place = account == null ? null : account.place(placeUri);
                if (enabled && place != null && DavAccounts.enabled(app)) {
                    Account android = android(account, place);
                    request(android, authority(android));
                }
            }
        });
    }

    /** Deletes the phone's copy of everything of an account that isn't switched on. */
    private static void removeUnwantedCopies(Context context, String accountId) {
        DavAccounts.Account account = DavAccounts.find(context, accountId);
        if (account == null) {
            return;
        }
        Set<String> calendars = new LinkedHashSet<>();
        Set<Account> wanted = wanted(DavAccounts.read(context)).keySet();
        for (DavAccounts.Place place : account.places) {
            if (place.enabled && place.isCalendar()) {
                calendars.add(place.uri);
            } else if (!place.isCalendar() && !wanted.contains(android(account, place))) {
                // Android deletes the contacts of an account together with the account.
                AccountManager.get(context).removeAccountExplicitly(android(account, place));
            }
        }
        Account android = new Account(account.androidName, DavAccounts.TYPE_CALENDARS);
        if (calendars.isEmpty()) {
            AccountManager.get(context).removeAccountExplicitly(android);
        } else if (PermissionState.hasCalendar(context)) {
            for (String uri : calendarsOnPhone(context, account)) {
                if (!calendars.contains(uri)) {
                    DavCalendarStore.delete(context.getContentResolver(), android, uri);
                }
            }
        }
    }

    /**
     * Removes an account: its copies on the phone, its settings and, for Nextcloud, the app password
     * on the server. Reports whether that password could be given back.
     */
    static void removeAccount(final Context context, final String accountId, final Done<Boolean> done) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Removing an account", new Runnable() {
            @Override
            public void run() {
                DavAccounts.Account account = DavAccounts.find(app, accountId);
                if (account == null) {
                    deliver(done, true);
                    return;
                }
                for (Account android : wanted(java.util.Collections.singletonList(account)).keySet()) {
                    ContentResolver.cancelSync(android, authority(android));
                    AccountManager.get(app).removeAccountExplicitly(android);
                }
                boolean valid = account.appPassword && !DavStateStore.signInNeeded(app, accountId);
                String password = DavSecretStore.password(app, accountId);
                close(app, accountId, null);
                DavAccounts.remove(app, accountId);
                DavSecretStore.remove(app, accountId);
                DavStateStore.remove(app, accountId);
                if (DavAccounts.read(app).isEmpty()) {
                    DavAccounts.setEnabled(app, false);
                }
                apply(app, "account removed");
                // Last, because a server that can't be reached takes a while to give up on.
                boolean revoked = !valid
                        || DavSignIn.revoke(app, URI.create(account.server), account.username, password);
                LogStore.append(app, "sync", "Account removed" + (revoked ? "" : "; its app password is still valid"));
                deliver(done, revoked);
            }
        });
    }

    /** Removes an Android account of this app that belongs to nothing any more, with its copies. */
    static void removeLeftover(final Context context, final Account account) {
        final Context app = context.getApplicationContext();
        onWorker(app, "Removing a left-over account", new Runnable() {
            @Override
            public void run() {
                AccountManager.get(app).removeAccountExplicitly(account);
                DavStateStore.changed(app);
            }
        });
    }

    /** Ends running syncs before a restore replaces the settings. Waits for them; not for the main thread. */
    static void stop(Context context) {
        for (Account account : androidAccounts(context)) {
            ContentResolver.setSyncAutomatically(account, authority(account), false);
            ContentResolver.cancelSync(account, authority(account));
        }
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!DavStateStore.progress().isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
