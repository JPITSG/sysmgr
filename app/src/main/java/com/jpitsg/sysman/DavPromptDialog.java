package com.jpitsg.sysman;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Shows what {@link DavPrompts} has put into words, with both versions of each detail and a button per choice. */
final class DavPromptDialog extends FittedDialog {
    interface Listener {
        void onChoice(DavPrompts.Choice choice);
    }

    private final DavPrompts.Prompt prompt;
    private final String laterLabel;
    private final Listener listener;

    /** @param laterLabel the button that leaves everything as it is */
    DavPromptDialog(Context context, DavPrompts.Prompt prompt, String laterLabel, Listener listener) {
        super(context, Ui.DIALOG_WIDTH_FRACTION, 0f);
        this.prompt = prompt;
        this.laterLabel = laterLabel;
        this.listener = listener;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Context c = getContext();
        LinearLayout root = Ui.dialogCard(c);
        root.addView(Ui.dialogTitle(c, prompt.title), Ui.matchWrap());

        // Long texts scroll inside the card, so the buttons are always on screen.
        LinearLayout body = new LinearLayout(c);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView message = Ui.dialogSubtitle(c, prompt.message);
        message.setTextSize(14);
        body.addView(message, Ui.matchWrap());
        for (DavPrompts.Difference difference : prompt.differences) {
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.topMargin = Ui.dp(c, Ui.GAP);
            body.addView(comparison(c, difference), lp);
        }
        body.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, 4));
        ScrollView scroll = new ScrollView(c);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        for (int i = 0; i < prompt.choices.size(); i++) {
            final DavPrompts.Choice choice = prompt.choices.get(i);
            View.OnClickListener click = new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    dismiss();
                    listener.onChoice(choice);
                }
            };
            addButton(root, choice.danger ? Ui.dangerButton(c, choice.label, click)
                    : i == 0 ? Ui.primaryButton(c, choice.label, click) : Ui.tonalButton(c, choice.label, click));
        }
        addButton(root, Ui.neutralButton(c, prompt.choices.isEmpty() ? "Close" : laterLabel,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        dismiss();
                    }
                }));
        setContentView(root);
    }

    private static void addButton(LinearLayout root, Button button) {
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(root.getContext(), Ui.GAP - 2);
        root.addView(button, lp);
    }

    private View comparison(Context c, DavPrompts.Difference difference) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundedFill(Ui.COLOR_GROUPED, Ui.dp(c, Ui.GROUP_CORNER), Ui.dp(c, 1), Ui.COLOR_BORDER));
        box.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12));
        box.addView(Ui.text(c, difference.heading, 13.5f, Ui.COLOR_TEXT, true), Ui.matchWrap());
        addVersion(box, prompt.first, difference.first);
        addVersion(box, prompt.second, difference.second);
        return box;
    }

    private static void addVersion(LinearLayout box, String label, String value) {
        if (value.isEmpty()) {
            return;
        }
        Context c = box.getContext();
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(c, 9);
        box.addView(Ui.text(c, label, 11.5f, Ui.COLOR_TEXT_FAINT, false), lp);
        LinearLayout.LayoutParams valueLp = Ui.matchWrap();
        valueLp.topMargin = Ui.dp(c, 2);
        box.addView(Ui.text(c, value, 14, Ui.COLOR_TEXT, false), valueLp);
    }
}
