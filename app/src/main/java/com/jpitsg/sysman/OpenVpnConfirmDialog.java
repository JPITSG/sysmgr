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

    static void show(Context context, String title, CharSequence message, String confirmLabel,
                     boolean danger, Listener listener) {
        show(context, title, message, "Cancel", confirmLabel, danger, listener);
    }

    static void show(Context context, String title, CharSequence message, String cancelLabel, String confirmLabel,
                     boolean danger, Listener listener) {
        new ConfirmDialog(context, title, message, cancelLabel, confirmLabel, danger, listener).show();
    }

    /** Only something to read, with a button to close it. */
    static void info(Context context, String title, String message) {
        new ConfirmDialog(context, title, message, "Close", null, false, null).show();
    }

    private static final class ConfirmDialog extends FittedDialog {
        private final String title;
        private final CharSequence message;
        private final String cancelLabel;
        private final String confirmLabel;
        private final boolean danger;
        private final Listener listener;

        ConfirmDialog(Context context, String title, CharSequence message, String cancelLabel, String confirmLabel,
                      boolean danger, Listener listener) {
            super(context, Ui.DIALOG_WIDTH_FRACTION, 0f);
            this.title = title;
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
            messageView.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, Ui.GAP + 4));
            // A long message scrolls inside the card, so the buttons are always on screen.
            ScrollView messageScroll = new ScrollView(c);
            messageScroll.addView(messageView);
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

    private static LinearLayout.LayoutParams buttonParams(Context c, boolean leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (leftMargin) {
            lp.setMargins(Ui.dp(c, Ui.GAP), 0, 0, 0);
        }
        return lp;
    }
}
