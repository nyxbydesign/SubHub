package com.subhub.app.util;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.subhub.app.R;

/** A single settings row: label and description on the start side, the native switch on the end. */
public final class SettingsToggleRow {
    private SettingsToggleRow() {}

    public static LinearLayout add(LinearLayout parent, StateToggle toggle, int help) {
        TextView caption = (TextView) LayoutInflater.from(parent.getContext())
                .inflate(R.layout.view_form_help, parent, false);
        caption.setText(help);
        return add(parent, toggle, caption);
    }

    public static LinearLayout add(LinearLayout parent, StateToggle toggle, TextView caption) {
        Context context = parent.getContext();
        int slot = parent.indexOfChild(toggle);
        if (slot >= 0) parent.removeView(toggle);
        else slot = parent.getChildCount();
        if (caption.getParent() == parent) parent.removeView(caption);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.setTag("settings_toggle_row");

        LinearLayout copy = new LinearLayout(context);
        copy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams copySize = new LinearLayout.LayoutParams(0, -2, 1);
        copySize.setMarginEnd(context.getResources().getDimensionPixelSize(R.dimen.ui_gap_control));
        row.addView(copy, copySize);

        CharSequence title = toggle.getText();
        TextView label = new TextView(context);
        label.setText(title);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, toggle.getTextSize());
        label.setTextColor(toggle.getTextColors());
        label.setIncludeFontPadding(false);
        copy.addView(label, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams captionSize = new LinearLayout.LayoutParams(-1, -2);
        captionSize.topMargin = Math.round(context.getResources().getDisplayMetrics().density * 2);
        copy.addView(caption, captionSize);

        toggle.setText("");
        toggle.setContentDescription(title + ". " + caption.getText());
        row.addView(toggle, new LinearLayout.LayoutParams(-2, -2));
        // Retain a single accessible switch and its checked state; tapping the copy also toggles it.
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        copy.setOnClickListener(v -> { if (toggle.isEnabled()) toggle.performClick(); });
        copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(row, slot, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }
}
