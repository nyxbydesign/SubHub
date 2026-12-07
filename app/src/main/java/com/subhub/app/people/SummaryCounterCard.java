package com.subhub.app.people;

import android.content.Context;
import android.text.Layout;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.StringRes;
import androidx.core.view.ViewCompat;

import com.subhub.app.R;

/** Summary cards share centered counter columns that stack when their values need room. */
public final class SummaryCounterCard {
    public record Counter(CharSequence number, @StringRes int label) {}

    private SummaryCounterCard() {}

    public static LinearLayout add(LinearLayout parent, String rowTag, Counter... counters) {
        return addCard(parent, rowTag, false, counters);
    }

    public static LinearLayout addWrapping(LinearLayout parent, String rowTag, Counter... counters) {
        return addCard(parent, rowTag, true, counters);
    }

    private static LinearLayout addCard(LinearLayout parent, String rowTag, boolean wrapCaptions, Counter... counters) {
        LinearLayout card = PersonUi.card(parent);
        CounterRow row = wrapCaptions ? addWrappingRow(card, rowTag) : addRow(card, rowTag);
        for (Counter counter : counters) row.add(counter);
        return card;
    }

    public static CounterRow addRow(LinearLayout card, String rowTag) {
        return addRow(card, rowTag, false);
    }

    public static CounterRow addWrappingRow(LinearLayout card, String rowTag) {
        return addRow(card, rowTag, card.getResources().getConfiguration().fontScale < 1.3f);
    }

    private static CounterRow addRow(LinearLayout card, String rowTag, boolean wrapCaptions) {
        CounterRow row = new CounterRow(card.getContext(), wrapCaptions);
        row.setTag(rowTag);
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    public static final class CounterRow extends LinearLayout {
        private final int inset;
        private final int stackedGap;
        private final boolean wrapCaptions;

        CounterRow(Context context, boolean wrapCaptions) {
            super(context);
            inset = PersonUi.dp(context, 2);
            stackedGap = PersonUi.dp(context, 8);
            this.wrapCaptions = wrapCaptions;
            setGravity(wrapCaptions ? Gravity.TOP : Gravity.CENTER_VERTICAL);
            setBaselineAligned(false);
        }

        public LinearLayout addCell() {
            LinearLayout column = PersonUi.column(getContext());
            column.setPadding(inset, 0, inset, 0);
            addView(column, new LayoutParams(0, -2, 1));
            return column;
        }

        void add(Counter counter) {
            Context context = getContext();
            LinearLayout column = addCell();
            TextView value = PersonUi.text(column, counter.number(), true);
            value.setTextSize(26);
            value.setIncludeFontPadding(false);
            value.setPadding(0, 0, 0, PersonUi.dp(context, 4));
            value.setTextColor(context.getColor(R.color.accent_text));
            value.setGravity(Gravity.CENTER_HORIZONTAL);
            ViewCompat.setAccessibilityHeading(value, false);

            TextView label = PersonUi.text(column, context.getString(counter.label()), false);
            label.setTextSize(12);
            label.setIncludeFontPadding(false);
            label.setPadding(0, 0, 0, 0);
            label.setGravity(Gravity.CENTER_HORIZONTAL);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            boolean stacked = getChildCount() > 1 && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                    && desiredCellWidth() > MeasureSpec.getSize(widthSpec) / getChildCount();
            int orientation = stacked ? VERTICAL : HORIZONTAL;
            if (getOrientation() != orientation) {
                setOrientation(orientation);
                for (int i = 0; i < getChildCount(); i++) {
                    LayoutParams params = (LayoutParams) getChildAt(i).getLayoutParams();
                    params.width = stacked ? LayoutParams.MATCH_PARENT : 0;
                    params.weight = stacked ? 0 : 1;
                    params.topMargin = stacked && i > 0 ? stackedGap : 0;
                }
            }
            super.onMeasure(widthSpec, heightSpec);
        }

        private int desiredCellWidth() {
            float widest = 0;
            for (int i = 0; i < getChildCount(); i++) {
                LinearLayout column = (LinearLayout) getChildAt(i);
                int measuredChildren = wrapCaptions ? Math.min(1, column.getChildCount()) : column.getChildCount();
                for (int j = 0; j < measuredChildren; j++) {
                    TextView text = (TextView) column.getChildAt(j);
                    widest = Math.max(widest, Layout.getDesiredWidth(text.getText(), text.getPaint()));
                }
            }
            return (int) Math.ceil(widest) + 2 * inset;
        }
    }
}
