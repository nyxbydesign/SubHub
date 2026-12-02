package com.subhub.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.text.Layout;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Checks the rendered digit/caption alignment shared by summary counters. */
public final class SummaryCounterLayoutWitness {
    private SummaryCounterLayoutWitness() {}

    public static void assertResponsive(LinearLayout row, int fields) {
        assertNotNull(row);
        if (row.getOrientation() == LinearLayout.VERTICAL) assertStack(row, fields);
        else assertRow(row, fields);
    }

    public static void assertRow(LinearLayout row, int columns) {
        assertEquals(LinearLayout.HORIZONTAL, row.getOrientation());
        assertEquals(columns, row.getChildCount());
        boolean wrapCaptions = (row.getGravity() & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP;
        for (int i = 0; i < columns; i++) {
            ViewGroup cell = (ViewGroup) row.getChildAt(i);
            assertEquals((double) row.getWidth() / columns, cell.getWidth(), 1);
            if (wrapCaptions) assertEquals(0, cell.getTop());
            else assertEquals(row.getHeight(), cell.getTop() + cell.getBottom(), 1);
            assertCentered(cell);
        }
    }

    public static void assertStack(LinearLayout row, int fields) {
        assertEquals(LinearLayout.VERTICAL, row.getOrientation());
        assertEquals(fields, row.getChildCount());
        for (int i = 0; i < fields; i++) {
            ViewGroup cell = (ViewGroup) row.getChildAt(i);
            assertEquals(row.getWidth(), cell.getWidth());
            assertCentered(cell);
        }
    }

    private static void assertCentered(ViewGroup cell) {
        TextView number = (TextView) cell.getChildAt(0);
        TextView caption = (TextView) cell.getChildAt(1);
        assertTrue(number.getBottom() <= caption.getTop());
        assertTextCentered(cell, number);
        assertTextCentered(cell, caption);
    }

    private static void assertTextCentered(ViewGroup cell, TextView text) {
        Layout lines = text.getLayout();
        assertNotNull(lines);
        for (int i = 0; i < lines.getLineCount(); i++) {
            assertEquals(0, lines.getEllipsisCount(i));
            assertTrue(lines.getLineMax(i) <= lines.getWidth() + 1);
            float center = text.getLeft() + text.getPaddingLeft()
                    + (lines.getLineLeft(i) + lines.getLineRight(i)) / 2;
            assertEquals(cell.getWidth() / 2f, center, 1.5f);
        }
    }
}
