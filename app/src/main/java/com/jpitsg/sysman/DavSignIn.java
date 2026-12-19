package com.jpitsg.sysman;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.List;
import java.util.Set;

/**
 * Signing in. With Nextcloud the user approves this app in the browser and the server hands out a
 * password made for it alone, so the real one is never seen here (Login Flow v2). Other servers get
 * the user name and password that were typed in.
 *
 * <p>Waiting for the browser survives the app being closed: what is needed to carry on is saved, and
 * {@link #resume} picks it up again.
 */
final class DavSignIn {
    static final int IDLE = 0;
    /** Talking to the server. */
    static final int WORKING = 1;
    /** The sign-in page is ready; {@link #url()} has to be opened in the browser. */
    static final int OPEN_BROWSER = 2;
    /** Waiting for the user to approve in the browser. */
    static final int WAITING = 3;
    /** The server leads to another host, {@link #host()}, and the user has to agree to that. */
    static final int CONFIRM_HOST = 4;
    static final int FAILED = 5;

    private static final String USER_AGENT = "System Manager (Android)";
    private static final long GIVE_UP_AFTER_MILLIS = 20L * 60_000;
    private static final long POLL_EVERY_MILLIS = 1000L;

    private static volatile int phase = IDLE;
    private static volatile String message = "";
    private static volatile String url = "";
    private static volatile String host = "";
    /** Grows with every attempt, so that an older one notices it has been replaced. */
    private static volatile int attempt;
    /** What to do once the user has agreed to {@link #host}. */
    private static volatile Request waiting;

    /** One sign-in from start to end. */
    private static final class Request {
        /** The account that signs in again, or "" for a new one. */
        String accountId = "";
        String server = "";
        boolean nextcloud;
        String username = "";
        String password = "";
        String token = "";
        String endpoint = "";
        long startedAt = System.currentTimeMillis();
        final Set<String> hosts = DavSyncRun.hosts();

        String write() {
            try {
                // The password isn't part of it: by the time there is one, no waiting is left to do.
                return new JSONObject().put("account", accountId).put("server", server).put("token", token)
                        .put("endpoint", endpoint).put("started", startedAt)
                        .put("hosts", new org.json.JSONArray(hosts)).toString();
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        static Request read(String text) {
            try {
                JSONObject object = new JSONObject(text);
                Request request = new Request();
                request.nextcloud = true;
                request.accountId = object.getString("account");
                request.server = object.getString("server");
                request.token = object.getString("token");
                request.endpoint = object.getString("endpoint");
                request.startedAt = object.getLong("started");
                for (int i = 0; i < object.getJSONArray("hosts").length(); i++) {
                    request.hosts.add(object.getJSONArray("hosts").getString(i));
                }
                return request;
            } catch (JSONException e) {
                return null;
            }
        }
    }

    private DavSignIn() {
    }

    static int phase() {
        return phase;
    }

    static String message() {
        return message;
    }

    static String url() {
        return url;
    }

    static String host() {
        return host;
    }

    private static void set(Context context, int newPhase, String newMessage) {
        phase = newPhase;
        message = newMessage;
        DavStateStore.changed(context);
    }

    /** Asks a Nextcloud server for its sign-in page. {@code accountId} is "" for a new account. */
    static void nextcloud(Context context, String typed, String accountId) {
        Request request = new Request();
        request.nextcloud = true;
        request.accountId = accountId;
        start(context, request, typed);
    }

    static void other(Context context, String typed, String username, String password, String accountId) {
        Request request = new Request();
        request.accountId = accountId;
        request.username = username.trim();
        request.password = password;
        start(context, request, typed);
    }

    private static void start(Context context, Request request, String typed) {
        URI server = DavUrl.fromTyped(typed);
        if (server == null) {
            set(context, FAILED, "That isn't a server address. It looks like cloud.example.com");
            return;
        }
        request.server = server.toString();
        request.hosts.add(DavUrl.host(server));
        run(context.getApplicationContext(), request);
    }

    static void cancel(Context context) {
        attempt++;
        final Context app = context.getApplicationContext();
        final Request request = waiting;
        waiting = null;
        if (request != null && request.nextcloud && !request.password.isEmpty()) {
            DavManager.onWorker(app, "Giving the app password back", new Runnable() {
                @Override
                public void run() {
                    revoke(app, URI.create(request.server), request.username, request.password);
                }
            });
        }
        DavSecretStore.setPendingSignIn(context, "");
        set(context, IDLE, "");
    }

    /** The user agreed to the other host. */
    static void confirmHost(Context context) {
        Request request = waiting;
        if (request != null) {
            waiting = null;
            request.hosts.add(host);
            run(context.getApplicationContext(), request);
        }
    }

    /** The browser has been opened. */
    static void browserOpened(Context context) {
        if (phase == OPEN_BROWSER) {
            set(context, WAITING, "");
        }
    }

    /** Carries on with a sign-in that was waiting for the browser when the app was closed. */
    static void resume(Context context) {
        String pending = DavSecretStore.pendingSignIn(context);
        if (phase != IDLE || pending.isEmpty()) {
            return;
        }
        Request request = Request.read(pending);
        if (request == null || System.currentTimeMillis() - request.startedAt > GIVE_UP_AFTER_MILLIS) {
            DavSecretStore.setPendingSignIn(context, "");
            return;
        }
        set(context, WAITING, "");
        run(context.getApplicationContext(), request);
    }

    private static void run(final Context context, final Request request) {
        final int mine = ++attempt;
        if (phase != WAITING) {
            set(context, WORKING, "");
        }
        Thread thread = new Thread("CalendarSignIn") {
            @Override
            public void run() {
                try {
                    if (request.nextcloud && request.password.isEmpty() && !browser(context, request, mine)) {
                        return;
                    }
                    finish(context, request, mine);
                } catch (DavException e) {
                    if (mine != attempt) {
                        return;
                    }
                    if (e.kind == DavException.OTHER_HOST) {
                        host = e.host;
                        waiting = request;
                        set(context, CONFIRM_HOST, "");
                        return;
                    }
                    fail(context, request, explain(request, e));
                } catch (IOException | JSONException | RuntimeException e) {
                    if (mine == attempt) {
                        LogStore.append(context, "sync", "Sign-in failed: " + e.getClass().getSimpleName());
                        fail(context, request, "The server's answer makes no sense");
                    }
                }
            }
        };
        thread.setDaemon(true);
        thread.start();
    }

    private static void fail(Context context, Request request, String reason) {
        DavSecretStore.setPendingSignIn(context, "");
        if (request.nextcloud && !request.password.isEmpty()) {
            // A password nobody will use shouldn't stay valid on the server.
            revoke(context, URI.create(request.server), request.username, request.password);
        }
        set(context, FAILED, reason);
    }

    private static String explain(Request request, DavException e) {
        if (e.kind == DavException.SIGN_IN) {
            return request.nextcloud ? "The server refused the sign-in. Please try again"
                    : "The server refused the username or password";
        }
        return e.kind == DavException.NOT_FOUND ? "No calendars or address books were found at that address"
                : DavSyncRun.shown(e);
    }

    // ------------------------------------------------------------
    //  The browser step
    // ------------------------------------------------------------

    /** Gets a password through the browser. False when the attempt was given up or replaced. */
    private static boolean browser(Context context, Request request, int mine) throws IOException, JSONException {
        DavHttp http = new DavHttp(null, USER_AGENT, "", "", request.hosts);
        try {
            if (request.token.isEmpty() && !askForPage(context, http, request, mine)) {
                return false;
            }
            URI endpoint = URI.create(request.endpoint);
            String form = "token=" + URLEncoder.encode(request.token, "UTF-8");
            while (mine == attempt) {
                if (System.currentTimeMillis() - request.startedAt > GIVE_UP_AFTER_MILLIS) {
                    fail(context, request, "The sign-in wasn't finished in the browser");
                    return false;
                }
                try {
                    Thread.sleep(POLL_EVERY_MILLIS);
                    DavHttp.Response response = http.request("POST", endpoint, DavHttp.headers(
                            "Content-Type", "application/x-www-form-urlencoded"), form, 64 * 1024, false, true);
                    // 404 only means "not yet". The password itself is handed out exactly once.
                    if (response.status == 200) {
                        JSONObject answer = new JSONObject(response.text());
                        request.username = answer.getString("loginName");
                        request.password = answer.getString("appPassword");
                        DavSecretStore.setPendingSignIn(context, "");
                        if (mine != attempt) {
                            revoke(context, URI.create(request.server), request.username, request.password);
                            return false;
                        }
                        set(context, WORKING, "");
                        return true;
                    }
                } catch (DavException e) {
                    if (e.kind != DavException.TEMPORARY) {
                        throw e;
                    }
                    // While the browser is in front, Android may cut this app's connections.
                } catch (InterruptedException e) {
                    return false;
                }
            }
            return false;
        } finally {
            http.close();
        }
    }

    private static boolean askForPage(Context context, DavHttp http, Request request, int mine)
            throws IOException, JSONException {
        URI server = DavUrl.collection(URI.create(request.server));
        DavHttp.Response response = http.request("POST", DavUrl.child(server, "index.php/login/v2"), null, "",
                64 * 1024, true, true);
        if (!request.hosts.contains(DavUrl.host(response.uri))) {
            throw DavException.otherHost(DavUrl.host(response.uri));
        }
        JSONObject answer = null;
        if (response.status == 200) {
            try {
                answer = new JSONObject(response.text());
            } catch (JSONException ignored) {
                // Some other website.
            }
        }
        if (answer == null || !answer.has("poll")) {
            if (response.status >= 500 || response.status == 429) {
                throw DavException.forStatus(response.status, "Signing in");
            }
            fail(context, request, "That address doesn't offer Nextcloud's sign-in. Check it, or use Other Server");
            return false;
        }
        if (mine != attempt) {
            return false;
        }
        String login = encrypted(request, server, answer.getString("login"));
        request.endpoint = encrypted(request, server, answer.getJSONObject("poll").getString("endpoint"));
        request.token = answer.getJSONObject("poll").getString("token");
        request.startedAt = System.currentTimeMillis();
        DavSecretStore.setPendingSignIn(context, request.write());
        url = login;
        set(context, OPEN_BROWSER, "");
        return true;
    }

    /**
     * Behind some proxies a server gives out its own addresses as http. On the host the user typed
     * the https address is kept; another host first has to be agreed to.
     */
    private static String encrypted(Request request, URI server, String given) throws DavException {
        URI uri = DavUrl.resolve(server, given);
        if (DavUrl.host(uri).equals(DavUrl.host(server))) {
            return "https".equals(uri.getScheme()) ? given
                    : DavUrl.resolve(server, uri.getRawPath()) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        }
        if (!request.hosts.contains(DavUrl.host(uri))) {
            throw DavException.otherHost(DavUrl.host(uri));
        }
        if (!"https".equals(uri.getScheme())) {
            throw new DavException(DavException.PROTOCOL, "The server leads to an unencrypted address");
        }
        return given;
    }

    /** Gives an app password back, so that it stops working at once. */
    static boolean revoke(Context context, URI server, String username, String password) {
        try (DavHttp http = new DavHttp(null, USER_AGENT, username, password, DavSyncRun.hosts(DavUrl.host(server)))) {
            http.signInUnasked();
            DavHttp.Response response = http.request("DELETE",
                    DavUrl.child(server, "ocs/v2.php/core/apppassword?format=json"),
                    DavHttp.headers("OCS-APIRequest", "true"), null, 64 * 1024, false, true);
            if (response.status == 200 || response.status == 401) {
                return true;
            }
            LogStore.append(context, "sync", "The app password wasn't revoked: the server answered " + response.status);
        } catch (IOException e) {
            LogStore.append(context, "sync", "The app password wasn't revoked: " + e.getMessage());
        }
        return false;
    }

    // ------------------------------------------------------------
    //  Setting the account up
    // ------------------------------------------------------------

    private static void finish(Context context, Request request, int mine) throws IOException {
        URI server = URI.create(request.server);
        DavClient client = DavSyncRun.client(request.username, request.password, request.hosts);
        DavAccounts.Account account = new DavAccounts.Account();
        try {
            DavClient.Places places = client.discover(server);
            account.server = request.server;
            account.username = request.username;
            account.displayName = places.displayName;
            account.principal = places.principal;
            account.appPassword = request.nextcloud;
            account.host = DavUrl.shownHost(server);
            account.trustedHosts.addAll(request.hosts);
            account.calendarHomes.addAll(places.calendarHomes);
            account.contactHomes.addAll(places.contactHomes);
            account.addresses.addAll(places.addresses);
            Set<String> taken = DavAccounts.androidNames(context);
            account.androidName = DavAccounts.free(request.username.contains("@")
                    ? request.username + " (" + account.host + ")" : request.username + "@" + account.host, taken);
            for (String kind : new String[]{DavClient.KIND_CALENDAR, DavClient.KIND_CONTACTS}) {
                List<DavClient.Collection> found = new java.util.ArrayList<>();
                for (String home : DavClient.KIND_CALENDAR.equals(kind) ? places.calendarHomes : places.contactHomes) {
                    found.addAll(client.collections(home, kind, places.principal));
                }
                DavAccounts.merge(account, kind, found, true, taken);
            }
        } finally {
            client.close();
        }
        if (mine != attempt) {
            if (request.nextcloud) {
                revoke(context, server, request.username, request.password);
            }
            return;
        }
        if (request.accountId.isEmpty()) {
            for (DavAccounts.Account other : DavAccounts.read(context)) {
                if (other.host.equals(account.host) && other.principal.equals(account.principal)
                        && (!account.principal.isEmpty() || other.username.equalsIgnoreCase(account.username))) {
                    fail(context, request, "This account is already set up");
                    return;
                }
            }
            DavSecretStore.setPassword(context, account.id, request.password);
            boolean first = DavAccounts.read(context).isEmpty();
            DavAccounts.add(context, account);
            if (first) {
                DavAccounts.setEnabled(context, true);
            }
            LogStore.append(context, "sync", "Account added with " + account.places.size()
                    + " calendars and address books");
        } else {
            final DavAccounts.Account old = DavAccounts.find(context, request.accountId);
            if (old == null) {
                fail(context, request, "That account has been removed meanwhile");
                return;
            }
            if (!old.principal.equals(account.principal)
                    || account.principal.isEmpty() && !old.username.equalsIgnoreCase(account.username)) {
                fail(context, request, "You signed in as " + account.username + ", but this account belongs to "
                        + old.username + ". Nothing was changed");
                return;
            }
            final DavAccounts.Account fresh = account;
            DavAccounts.change(context, old.id, new DavAccounts.Change() {
                @Override
                public void apply(DavAccounts.Account stored) {
                    stored.username = fresh.username;
                    stored.appPassword = fresh.appPassword;
                    stored.trustedHosts.addAll(fresh.trustedHosts);
                }
            });
            DavSecretStore.setPassword(context, old.id, request.password);
            DavStateStore.setSignInNeeded(context, old.id, false);
            LogStore.append(context, "sync", "Signed in again");
        }
        set(context, IDLE, "");
        DavManager.syncNow(context, null);
    }
}
