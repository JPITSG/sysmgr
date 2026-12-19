package com.jpitsg.sysman;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Passwords of the calendar and contacts accounts, kept out of ordinary configuration reads like
 * {@link VncSecretStore}. With Nextcloud this is an app password made for this app alone, which
 * the user can revoke on the server. A full system backup includes it, so a new phone can carry on.
 */
final class DavSecretStore {
    private static final String PREFS = "system_manager_sync_secret";
    private static final String PASSWORD = "password_";
    private static final String KEY_PENDING = "pending_sign_in";

    private DavSecretStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String password(Context context, String accountId) {
        return prefs(context).getString(PASSWORD + accountId, "");
    }

    static void setPassword(Context context, String accountId, String password) {
        prefs(context).edit().putString(PASSWORD + accountId, password).apply();
    }

    static void remove(Context context, String accountId) {
        prefs(context).edit().remove(PASSWORD + accountId).apply();
    }

    /** A sign-in that waits for the browser. It survives the app being closed meanwhile. */
    static String pendingSignIn(Context context) {
        return prefs(context).getString(KEY_PENDING, "");
    }

    static void setPendingSignIn(Context context, String pending) {
        prefs(context).edit().putString(KEY_PENDING, pending).apply();
    }
}
