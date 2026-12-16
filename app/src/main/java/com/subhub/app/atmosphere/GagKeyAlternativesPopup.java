package com.subhub.app.atmosphere;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupWindow;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** A held key commits an alternate when the finger slides onto it and releases. */
final class GagKeyAlternativesPopup {
    private static final int PANEL_COLOR = 0xff363638;
    private static final int PANEL_BORDER = 0xff515156;
    private final View keyboard;
    private final IntSupplier accent;
    private final ArrayList<Button> buttons = new ArrayList<>();
    private PopupWindow popup;
    private View heldKey;
    private Button highlighted;
    private boolean hapticChoices;

    GagKeyAlternativesPopup(View keyboard, IntSupplier accent) {
        this.keyboard = keyboard;
        this.accent = accent;
    }

    boolean show(View key, List<String> choices, Consumer<String> select) {
        return show(key, choices, select, 44, 20, true);
    }

    boolean showActions(View card, List<String> actions, Consumer<String> select) {
        return show(card, actions, select, 112, 16, false);
    }

    private boolean show(View key, List<String> choices, Consumer<String> select, int cellDp, int textSize,
            boolean hapticChoices) {
        dismiss();
        Rect window = new Rect();
        key.getWindowVisibleDisplayFrame(window);
        if (choices.isEmpty() || window.width() <= 0 || window.height() <= 0
                || !key.isAttachedToWindow() || !keyboard.isAttachedToWindow()) return false;
        int inset = Math.min(dp(4), (Math.min(window.width(), window.height()) - 1) / 2);
        int availableWidth = window.width() - 2 * inset;
        int availableHeight = window.height() - 2 * inset;
        int rows = choices.size() > 5 ? 2 : 1;
        int columns = (choices.size() + rows - 1) / rows;
        int cell = Math.min(dp(cellDp), availableWidth / columns);
        int heightPerRow = Math.min(dp(rows == 2 ? 40 : 46), availableHeight / rows);
        if (cell == 0 || heightPerRow == 0) return false;
        int width = columns * cell + 2 * inset;
        int height = rows * heightPerRow + 2 * inset;
        LinearLayout content = new LinearLayout(key.getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        content.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        content.setPadding(inset, inset, inset, inset);
        GradientDrawable background = surface(PANEL_COLOR, dp(14));
        background.setStroke(dp(1), PANEL_BORDER);
        for (int index = 0; index < choices.size(); ) {
            LinearLayout row = new LinearLayout(key.getContext());
            row.setGravity(Gravity.CENTER_HORIZONTAL);
            content.addView(row, new LinearLayout.LayoutParams(-1, heightPerRow));
            for (int column = 0; column < columns && index < choices.size(); column++, index++) {
                String choice = choices.get(index);
                Button button = new Button(key.getContext());
                button.setText(choice);
                button.setAllCaps(false);
                button.setTextSize(textSize);
                button.setIncludeFontPadding(false);
                button.setGravity(Gravity.CENTER);
                button.setPadding(0, 0, 0, 0);
                button.setMinimumWidth(0);
                button.setMinWidth(0);
                styleOption(button);
                button.setOnClickListener(view -> {
                    if (!buttons.contains(view)) return;
                    dismiss();
                    select.accept(choice);
                });
                row.addView(button, new LinearLayout.LayoutParams(cell, -1));
                buttons.add(button);
            }
        }
        PopupWindow panel = new PopupWindow(content, width, height, false);
        panel.setBackgroundDrawable(background);
        panel.setOutsideTouchable(true);
        panel.setAnimationStyle(0);
        panel.setElevation(dp(6));
        var offset = above(key, window, width, height, dp(4));
        heldKey = key;
        this.hapticChoices = hapticChoices;
        popup = panel;
        panel.setOnDismissListener(() -> {
            if (popup == panel) clear();
        });
        try {
            panel.showAsDropDown(key, offset.x(), offset.y(), Gravity.LEFT);
        } catch (WindowManager.BadTokenException | IllegalArgumentException detached) {
            dismiss();
            return false;
        }
        return true;
    }

    record Offset(int x, int y) { }

    /** PopupWindow translates offsets from the anchor's left and bottom into the IME window. */
    static Offset above(View anchor, Rect visible, int width, int height, int gap) {
        int[] position = new int[2];
        anchor.getLocationOnScreen(position);
        int left = Math.max(visible.left, Math.min(position[0] + (anchor.getWidth() - width) / 2,
                visible.right - width));
        int top = Math.max(visible.top, Math.min(position[1] - height - gap, visible.bottom - height));
        return new Offset(left - position[0], top - position[1] - anchor.getHeight());
    }

    private void styleOption(Button button) {
        int[] selected = {android.R.attr.state_selected};
        int[] pressed = {android.R.attr.state_pressed};
        int[] ordinary = {};
        StateListDrawable backgrounds = new StateListDrawable();
        int highlight = accent.getAsInt();
        backgrounds.addState(selected, surface(highlight, dp(10)));
        backgrounds.addState(pressed, surface(highlight, dp(10)));
        backgrounds.addState(ordinary, surface(Color.TRANSPARENT, dp(10)));
        button.setBackground(backgrounds);
        button.setBackgroundTintList(null);
        int composite = androidx.core.graphics.ColorUtils.compositeColors(highlight, PANEL_COLOR);
        int contrast = androidx.core.graphics.ColorUtils.calculateContrast(Color.BLACK, composite)
                >= androidx.core.graphics.ColorUtils.calculateContrast(Color.WHITE, composite)
                ? Color.BLACK : Color.WHITE;
        button.setTextColor(new ColorStateList(new int[][]{selected, pressed, ordinary},
                new int[]{contrast, contrast, 0xfff6f6f6}));
    }

    private static GradientDrawable surface(int color, int radius) {
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(color);
        surface.setCornerRadius(radius);
        return surface;
    }

    boolean isShowingFor(View key) { return key == heldKey && popup != null && popup.isShowing(); }

    void dismiss() {
        PopupWindow previous = popup;
        clear();
        if (previous != null) previous.dismiss();
    }

    private void clear() {
        popup = null;
        heldKey = null;
        highlighted = null;
        hapticChoices = false;
        buttons.clear();
    }

    void highlight(View key, MotionEvent event, int pointer) {
        Button active = overKey(key, event, pointer) ? null : optionAt(key, event, pointer);
        if (active == highlighted) return;
        if (highlighted != null) highlighted.setSelected(false);
        highlighted = active;
        if (active != null) {
            active.setSelected(true);
            if (hapticChoices) key.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    void release(View key, MotionEvent event, int pointer) {
        Button active = overKey(key, event, pointer) ? null : optionAt(key, event, pointer);
        if (active != null) active.performClick();
        else dismiss();
    }

    private static boolean overKey(View key, MotionEvent event, int pointer) {
        float x = event.getX(pointer), y = event.getY(pointer);
        return 0 <= x && x < key.getWidth() && 0 <= y && y < key.getHeight();
    }

    private Button optionAt(View key, MotionEvent event, int pointer) {
        int[] offset = new int[2];
        key.getLocationOnScreen(offset);
        float x = offset[0] + event.getX(pointer);
        float y = offset[1] + event.getY(pointer);
        for (Button button : buttons) {
            if (!button.isLaidOut()) continue;
            button.getLocationOnScreen(offset);
            if (offset[0] <= x && x < offset[0] + button.getWidth()
                    && offset[1] <= y && y < offset[1] + button.getHeight()) return button;
        }
        return null;
    }

    private int dp(int value) {
        return Math.round(value * keyboard.getResources().getDisplayMetrics().density);
    }
}
