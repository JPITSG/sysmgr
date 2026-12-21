package com.jpitsg.sysman;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Asks which of the server's backups to restore. The latest one is chosen until the user picks another. */
final class RestoreBackupDialog extends FittedDialog {
    interface Listener {
        void onRestore(RemoteBackupClient.Backup backup);
    }

    private final String message;
    private final long latestMillis;
    private final Listener listener;
    /** Holds the list, or what there is instead of it: that it is loading, or why it can't be shown. */
    private LinearLayout choices;
    private Button restore;
    private RemoteBackupClient.Backup chosen;

    /** @param latestMillis when the latest backup was made, for a server too old to list them; 0 when unknown */
    RestoreBackupDialog(Context context, String message, long latestMillis, Listener listener) {
        super(context, Ui.DIALOG_WIDTH_FRACTION, 0f);
        this.message = message;
        this.latestMillis = latestMillis;
        this.listener = listener;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Context c = getContext();
        LinearLayout root = Ui.dialogCard(c);
        root.addView(Ui.dialogTitle(c, "Restore backup?"), Ui.matchWrap());

        // The list and the text scroll inside the card, so the buttons are always on screen.
        LinearLayout body = new LinearLayout(c);
        body.setOrientation(LinearLayout.VERTICAL);
        choices = new LinearLayout(c);
        choices.setOrientation(LinearLayout.VERTICAL);
        body.addView(choices, Ui.matchWrap());
        TextView messageView = Ui.dialogSubtitle(c, message);
        messageView.setTextSize(14);
        LinearLayout.LayoutParams messageLp = Ui.matchWrap();
        messageLp.topMargin = Ui.dp(c, Ui.GAP);
        body.addView(messageView, messageLp);
        body.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, Ui.GAP + 4));
        ScrollView scroll = new ScrollView(c);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttons = new LinearLayout(c);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        buttons.addView(Ui.neutralButton(c, "Cancel", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                dismiss();
            }
        }), wrap());
        restore = Ui.dangerButton(c, "Restore", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (chosen != null) {
                    dismiss();
                    listener.onRestore(chosen);
                }
            }
        });
        LinearLayout.LayoutParams restoreLp = wrap();
        restoreLp.leftMargin = Ui.dp(c, Ui.GAP);
        buttons.addView(restore, restoreLp);
        root.addView(buttons, Ui.matchWrap());
        setContentView(root);
        load();
    }

    private void load() {
        choose(null);
        showLoading();
        final Context app = getContext().getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<RemoteBackupClient.Backup> found = null;
                Exception failure = null;
                try {
                    found = RemoteBackupClient.list(app);
                } catch (Exception e) {
                    failure = e;
                }
                final List<RemoteBackupClient.Backup> backups = found != null || failure != null ? found
                        : Collections.singletonList(new RemoteBackupClient.Backup("", latestMillis, 0L));
                final Exception error = failure;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isShowing()) {
                            return;
                        }
                        if (error != null) {
                            LogStore.append(app, "backup", "Listing the backups failed: " + error);
                            showProblem("The backups on the server couldn't be listed. Check the connection.");
                        } else if (backups.isEmpty()) {
                            showProblem("There are no backups on the server.");
                        } else {
                            showBackups(backups);
                        }
                    }
                });
            }
        }, "SystemManagerBackupList").start();
    }

    private void showLoading() {
        Context c = getContext();
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(c, 52));
        ProgressBar spinner = new ProgressBar(c);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(Ui.COLOR_PRIMARY));
        row.addView(spinner, new LinearLayout.LayoutParams(Ui.dp(c, 24), Ui.dp(c, 24)));
        LinearLayout.LayoutParams textLp = wrap();
        textLp.leftMargin = Ui.dp(c, 12);
        row.addView(Ui.text(c, "Looking for backups", 14, Ui.COLOR_TEXT_DIM, false), textLp);
        choices.removeAllViews();
        choices.addView(row, Ui.matchWrap());
    }

    private void showProblem(String text) {
        Context c = getContext();
        choices.removeAllViews();
        choices.addView(Ui.text(c, text, 14, Ui.COLOR_TEXT, false), Ui.matchWrap());
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = Ui.dp(c, Ui.GAP);
        choices.addView(Ui.tonalButton(c, "Try Again", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                load();
            }
        }), lp);
    }

    private void showBackups(final List<RemoteBackupClient.Backup> backups) {
        Context c = getContext();
        RadioGroup group = new RadioGroup(c);
        GradientDrawable divider = Ui.roundedFill(Ui.COLOR_BORDER, 0, 0, 0);
        divider.setSize(0, Math.max(1, Ui.dp(c, 1)));
        group.setDividerDrawable(divider);
        group.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        for (int i = 0; i < backups.size(); i++) {
            RadioButton choice = new RadioButton(c);
            choice.setId(View.generateViewId());
            choice.setTag(backups.get(i));
            choice.setText(describe(backups.get(i), i == 0));
            choice.setTextSize(15);
            choice.setTextColor(Ui.COLOR_TEXT);
            choice.setLineSpacing(0, 1.15f);
            choice.setButtonTintList(new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{Ui.COLOR_PRIMARY, Ui.COLOR_TEXT_FAINT}));
            choice.setMinHeight(Ui.dp(c, 60));
            choice.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), 0, Ui.dp(c, 8));
            group.addView(choice, new RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup rows, int id) {
                View row = rows.findViewById(id);
                choose(row == null ? null : (RemoteBackupClient.Backup) row.getTag());
            }
        });
        group.check(group.getChildAt(0).getId());
        choices.removeAllViews();
        choices.addView(group, Ui.matchWrap());
    }

    private void choose(RemoteBackupClient.Backup backup) {
        chosen = backup;
        restore.setEnabled(backup != null);
        restore.setAlpha(backup != null ? 1f : 0.4f);
    }

    /** The date, and below it what else helps to tell the backups apart. */
    private static CharSequence describe(RemoteBackupClient.Backup backup, boolean latest) {
        // With seconds, as two backups made in a row would look the same without.
        SpannableStringBuilder text = new SpannableStringBuilder(backup.storedAtMillis <= 0L ? "Date unknown"
                : new SimpleDateFormat("d MMMM yyyy, HH:mm:ss", Locale.US).format(new Date(backup.storedAtMillis)));
        String details = (latest ? "Latest" : "")
                + (backup.storedAtMillis <= 0L ? "" : (latest ? " · " : "") + Ui.ago(backup.storedAtMillis))
                + (backup.sizeBytes <= 0L ? "" : " · " + OpenVpnService.formatBytes(backup.sizeBytes));
        int start = text.length();
        text.append('\n').append(details);
        text.setSpan(new RelativeSizeSpan(0.87f), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(Ui.COLOR_TEXT_DIM), start, text.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
