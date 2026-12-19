package com.jpitsg.sysman;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.util.List;

/**
 * Tells the user when Calendar &amp; Contacts needs them. Silent, one for everything that waits and
 * one for a sign-in that stopped working, and without names on the lock screen. Tapping one opens
 * the page with the question or the sign-in.
 */
final class DavNotifications {
    static final String OPEN_QUESTIONS = "questions";
    static final String OPEN_PAGE = "page";
    private static final String CHANNEL_ID = "system_manager_sync";
    private static final int QUESTION_ID = 7301;
    private static final int SIGN_IN_ID = 7302;

    private DavNotifications() {
    }

    /**
     * Brings both notifications in line with what is open. They only come up for something new;
     * one the user has swiped away stays away until then.
     */
    static void refresh(Context context, boolean newQuestion, boolean newSignIn) {
        Context app = context.getApplicationContext();
        NotificationManager manager = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        boolean on = DavAccounts.enabled(app);
        List<DavQuestions.Question> questions = DavQuestions.open(app);
        if (!on || questions.isEmpty()) {
            manager.cancel(QUESTION_ID);
        } else if (newQuestion || shown(manager, QUESTION_ID)) {
            DavQuestions.Question first = questions.get(0);
            boolean one = questions.size() == 1;
            show(app, manager, QUESTION_ID, one ? first.what() + " gone from the server"
                            : questions.size() + " questions about your calendars and contacts",
                    one ? "In " + first.placeName + ". Tap to choose what happens to them on this phone."
                            : "Tap to answer them.", OPEN_QUESTIONS);
        }
        DavAccounts.Account signIn = null;
        for (DavAccounts.Account account : DavAccounts.read(app)) {
            if (signIn == null && DavStateStore.signInNeeded(app, account.id)) {
                signIn = account;
            }
        }
        if (!on || signIn == null) {
            manager.cancel(SIGN_IN_ID);
        } else if (newSignIn) {
            show(app, manager, SIGN_IN_ID, "Sign in again to " + signIn.host,
                    "The server no longer accepts this phone's password. Nothing is lost.", OPEN_PAGE);
        }
    }

    private static boolean shown(NotificationManager manager, int id) {
        try {
            for (android.service.notification.StatusBarNotification notification : manager.getActiveNotifications()) {
                if (notification.getId() == id) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            // Then it is simply posted again.
        }
        return false;
    }

    private static void show(Context context, NotificationManager manager, int id, String title, String text,
                             String open) {
        // Without sound, like every channel made here. Yet not of low importance: Android bundles an
        // app's low ones, and a tap on the bundle opens the app instead of the question.
        ServiceNotifications.ensureChannel(context, CHANNEL_ID, "Calendar & Contacts",
                "When syncing needs a decision or a new sign-in", NotificationManager.IMPORTANCE_DEFAULT);
        Intent intent = new Intent(context, MainActivity.class)
                .putExtra(MainActivity.EXTRA_OPEN_SYNC, open)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // The request code keeps this apart from the other notifications that open the app.
        PendingIntent pending = PendingIntent.getActivity(context, id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification hidden = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_system_manager)
                .setContentTitle("Calendar & Contacts needs you")
                .build();
        try {
            manager.notify(id, new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_system_manager)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(hidden)
                    .build());
        } catch (RuntimeException e) {
            LogStore.append(context, "sync", "Notification failed: " + e.getClass().getSimpleName());
        }
    }
}
