package com.jpitsg.sysman;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** How syncing is going, per account: what the page and the tile show. */
final class DavStateStore {
    static final String ACTION_CHANGED = "com.jpitsg.sysman.action.SYNC_CHANGED";
    private static final String PREFS = "system_manager_sync_state";
    private static final String SUCCESS = "success_";
    private static final String ERROR = "error_";
    private static final String SIGN_IN = "sign_in_";

    /** What is being synced right now, or "". Only meaningful while this process lives. */
    private static volatile String calendarProgress = "";
    private static volatile String contactsProgress = "";

    private DavStateStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String prefix, String accountId, String kind) {
        return prefix + kind + "_" + accountId;
    }

    static long lastSuccess(Context context, String accountId, String kind) {
        return prefs(context).getLong(key(SUCCESS, accountId, kind), 0L);
    }

    /** Why the last sync of this kind didn't work, or "". */
    static String error(Context context, String accountId, String kind) {
        return prefs(context).getString(key(ERROR, accountId, kind), "");
    }

    static void setSuccess(Context context, String accountId, String kind) {
        prefs(context).edit().putLong(key(SUCCESS, accountId, kind), System.currentTimeMillis())
                .remove(key(ERROR, accountId, kind)).apply();
        changed(context);
    }

    static void setError(Context context, String accountId, String kind, String message) {
        prefs(context).edit().putString(key(ERROR, accountId, kind), message).apply();
        changed(context);
    }

    /** True after the server refused the password. Nothing is asked of it until the user signs in again. */
    static boolean signInNeeded(Context context, String accountId) {
        return prefs(context).getBoolean(SIGN_IN + accountId, false);
    }

    static void setSignInNeeded(Context context, String accountId, boolean needed) {
        prefs(context).edit().putBoolean(SIGN_IN + accountId, needed).apply();
        changed(context);
    }

    static void remove(Context context, String accountId) {
        SharedPreferences.Editor editor = prefs(context).edit();
        for (String key : prefs(context).getAll().keySet()) {
            if (key.endsWith("_" + accountId)) {
                editor.remove(key);
            }
        }
        editor.apply();
        changed(context);
    }

    static void setProgress(Context context, String kind, String text) {
        if (DavClient.KIND_CALENDAR.equals(kind)) {
            calendarProgress = text;
        } else {
            contactsProgress = text;
        }
        changed(context);
    }

    static String progress() {
        return calendarProgress.isEmpty() ? contactsProgress : calendarProgress;
    }

    static void changed(Context context) {
        Intent intent = new Intent(ACTION_CHANGED);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }
}
