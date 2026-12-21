package com.jpitsg.sysman;

import android.content.Context;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** App-styled confirmation dialog for destructive or state-changing actions. */
final class OpenVpnConfirmDialog {
    interface Listener {
        void onConfirm();
    }

    private OpenVpnConfirmDialog() {
    }

    static void show(Context context, String title, String message, String confirmLabel,
                     boolean danger, Listener listener) {
        show(context, title, message, "Cancel", confirmLabel, danger, listener);
    }

    static void show(Context context, String title, String message, String cancelLabel, String confirmLabel,
                     boolean danger, Listener listener) {
        new ConfirmDialog(context, title, null, message, cancelLabel, confirmLabel, danger, listener).show();
    }

    /** With what it is about set apart above the message. */
    static void show(Context context, String title, Subject subject, String message, String confirmLabel,
                     boolean danger, Listener listener) {
        new ConfirmDialog(context, title, subject, message, "Cancel", confirmLabel, danger, listener).show();
    }

    /** Only something to read, with a button to close it. */
    static void info(Context context, String title, String message) {
        new ConfirmDialog(context, title, null, message, "Close", null, false, null).show();
    }

    /** The one thing the question is about, such as the backup that would be restored. */
    static final class Subject {
        final String label;
        final String name;
        final String detail;

        Subject(String label, String name, String detail) {
            this.label = label;
            this.name = name;
            this.detail = detail;
        }
    }

    private static final class ConfirmDialog extends FittedDialog {
        private final String title;
        private final Subject subject;
        private final String message;
        private final String cancelLabel;
        private final String confirmLabel;
        private final boolean danger;
        private final Listener listener;

        ConfirmDialog(Context context, String title, Subject subject, String message, String cancelLabel,
                      String confirmLabel, boolean danger, Listener listener) {
            super(context, Ui.DIALOG_WIDTH_FRACTION, 0f);
            this.title = title;
            this.subject = subject;
            this.message = message;
            this.cancelLabel = cancelLabel;
            this.confirmLabel = confirmLabel;
            this.danger = danger;
            this.listener = listener;
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Context c = getContext();
            LinearLayout root = Ui.dialogCard(c);

            root.addView(Ui.dialogTitle(c, title), Ui.matchWrap());

            TextView messageView = Ui.dialogSubtitle(c, message);
            messageView.setTextSize(14);
            messageView.setPadding(0, Ui.dp(c, subject == null ? 8 : Ui.GAP + 2), 0, Ui.dp(c, Ui.GAP + 4));
            LinearLayout body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            if (subject != null) {
                LinearLayout.LayoutParams lp = Ui.matchWrap();
                lp.topMargin = Ui.dp(c, Ui.GAP);
                body.addView(subjectBox(c, subject), lp);
            }
            body.addView(messageView, Ui.matchWrap());
            // A long message scrolls inside the card, so the buttons are always on screen.
            ScrollView messageScroll = new ScrollView(c);
            messageScroll.addView(body);
            root.addView(messageScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout buttons = new LinearLayout(c);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            buttons.setGravity(Gravity.END);

            buttons.addView(Ui.neutralButton(c, cancelLabel, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                }
            }), buttonParams(c, false));
            root.addView(buttons, Ui.matchWrap());
            setContentView(root);
            if (confirmLabel == null) {
                return;
            }

            final View.OnClickListener confirmClick = new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                    listener.onConfirm();
                }
            };
            Button confirm = danger
                    ? Ui.dangerButton(c, confirmLabel, confirmClick)
                    : Ui.primaryButton(c, confirmLabel, confirmClick);
            buttons.addView(confirm, buttonParams(c, true));
        }
    }

    private static View subjectBox(Context c, Subject subject) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundedFill(Ui.COLOR_GROUPED, Ui.dp(c, Ui.GROUP_CORNER), Ui.dp(c, 1), Ui.COLOR_BORDER));
        box.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12));
        box.addView(Ui.text(c, subject.label, 11.5f, Ui.COLOR_TEXT_FAINT, false), Ui.matchWrap());
        LinearLayout.LayoutParams nameLp = Ui.matchWrap();
        nameLp.topMargin = Ui.dp(c, 2);
        box.addView(Ui.text(c, subject.name, 15.5f, Ui.COLOR_TEXT, true), nameLp);
        if (!subject.detail.isEmpty()) {
            LinearLayout.LayoutParams detailLp = Ui.matchWrap();
            detailLp.topMargin = Ui.dp(c, 2);
            box.addView(Ui.text(c, subject.detail, 13, Ui.COLOR_TEXT_DIM, false), detailLp);
        }
        return box;
    }

    private static LinearLayout.LayoutParams buttonParams(Context c, boolean leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (leftMargin) {
            lp.setMargins(Ui.dp(c, Ui.GAP), 0, 0, 0);
        }
        return lp;
    }
}
