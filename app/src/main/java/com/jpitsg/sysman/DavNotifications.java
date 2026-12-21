package com.jpitsg.sysman;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import java.util.List;

/**
 * Tells the user when Calendar &amp; Contacts needs them. Silent, one for everything that waits for an
 * answer, one for changes that couldn't be saved and one for a sign-in that stopped working, and
 * without names on the lock screen. Tapping one opens the page with what it is about.
 */
final class DavNotifications {
    static final String OPEN_QUESTIONS = "questions";
    static final String OPEN_PAGE = "page";
    private static final String CHANNEL_ID = "system_manager_sync";
    private static final int QUESTION_ID = 7301;
    private static final int SIGN_IN_ID = 7302;
    private static final int NOTICE_ID = 7303;
    /** How many changes the last notice was about. */
    private static final String COUNT = "com.jpitsg.sysman.count";

    /** Something the user should hear about, though there is nothing to decide. */
    static final class Notice {
        final String title;
        final String text;

        Notice(String title, String text) {
            this.title = title;
            this.text = text;
        }
    }

    private DavNotifications() {
    }

    /**
     * Brings the questions and the sign-in in line with what is open. They only come up for something
     * new; one the user has swiped away stays away until then.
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
        } else if (newQuestion || shown(manager, QUESTION_ID) != null) {
            boolean one = questions.size() == 1;
            show(app, manager, QUESTION_ID, one ? title(questions.get(0)) : questions.size() + " changes need you",
                    one ? text(questions.get(0)) : "Tap to decide about them, one after the other.", OPEN_QUESTIONS,
                    "Calendar & Contacts needs you", 1);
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
                    "The server no longer accepts this phone's password. Nothing is lost.", OPEN_PAGE,
                    "Calendar & Contacts needs you", 1);
        }
    }

    /** What a question is about, as a heading. */
    static String title(DavQuestions.Question question) {
        String count = DavText.count(question.files.size(), question.calendar);
        switch (question.type) {
            case DavQuestions.GONE:
                return count + (question.files.size() == 1 ? " is" : " are") + " gone from the server";
            case DavQuestions.DELETED_HERE:
                return question.files.size() == 1 ? "1 deletion is waiting for your OK"
                        : question.files.size() + " deletions are waiting for your OK";
            case DavQuestions.DELETED_THERE:
                return "“" + question.title + "” was deleted on the server";
            default:
                return "“" + question.title + "” was changed in two places";
        }
    }

    private static String text(DavQuestions.Question question) {
        switch (question.type) {
            case DavQuestions.GONE:
                return "In " + question.placeName + ". Tap to choose what happens to them on this phone.";
            case DavQuestions.DELETED_HERE:
                return "You deleted them on this phone, in " + question.placeName + ". Tap to choose what happens "
                        + "to them on the server.";
            case DavQuestions.DELETED_THERE:
                return "You had changed it on this phone. Tap to choose whether it comes back.";
            default:
                return "Tap to choose which version to keep.";
        }
    }

    /** Says what couldn't be saved. Together with what the last notice said, if that is still there. */
    static void tell(Context context, List<Notice> notices) {
        Context app = context.getApplicationContext();
        NotificationManager manager = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || notices.isEmpty()) {
            return;
        }
        Notification last = shown(manager, NOTICE_ID);
        int count = notices.size() + (last == null ? 0 : Math.max(1, last.extras.getInt(COUNT)));
        show(app, manager, NOTICE_ID, count == 1 ? notices.get(0).title
                        : count + " changes couldn't be saved on the server",
                count == 1 ? notices.get(0).text : "Tap to see what has become of them.", OPEN_PAGE,
                "Calendar & Contacts couldn't save a change", count);
    }

    /** A notification as it is in front of the user, or null. */
    private static Notification shown(NotificationManager manager, int id) {
        try {
            for (android.service.notification.StatusBarNotification notification : manager.getActiveNotifications()) {
                if (notification.getId() == id) {
                    return notification.getNotification();
                }
            }
        } catch (RuntimeException ignored) {
            // Then it is simply posted again.
        }
        return null;
    }

    /** @param hidden what a lock screen shows that keeps the rest to itself */
    private static void show(Context context, NotificationManager manager, int id, String title, String text,
                             String open, String hidden, int count) {
        // Without sound, like every channel made here. Yet not of low importance: Android bundles an
        // app's low ones, and a tap on the bundle opens the app instead of the question.
        ServiceNotifications.ensureChannel(context, CHANNEL_ID, "Calendar & Contacts",
                "When syncing needs a decision or a new sign-in, or a change couldn't be saved",
                NotificationManager.IMPORTANCE_DEFAULT);
        Intent intent = new Intent(context, MainActivity.class)
                .putExtra(MainActivity.EXTRA_OPEN_SYNC, open)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // The request code keeps this apart from the other notifications that open the app.
        PendingIntent pending = PendingIntent.getActivity(context, id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification locked = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_system_manager)
                .setContentTitle(hidden)
                .build();
        Bundle extras = new Bundle();
        extras.putInt(COUNT, count);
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
                    .setPublicVersion(locked)
                    .addExtras(extras)
                    .build());
        } catch (RuntimeException e) {
            LogStore.append(context, "sync", "Notification failed: " + e.getClass().getSimpleName());
        }
    }
}
