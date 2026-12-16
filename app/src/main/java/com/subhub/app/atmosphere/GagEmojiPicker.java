package com.subhub.app.atmosphere;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;

import com.subhub.app.R;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** In-keyboard picker that remembers only successfully inserted catalog entries. */
final class GagEmojiPicker extends LinearLayout {
    private static final int FREQUENT = -1;
    private static final int SEARCH_RESULTS = -2;
    private static final int HEADER_HEIGHT = 48;
    private static final int TAB_WIDTH = 44;
    private static final int FOOTER_BUTTON_WIDTH = 52;
    private static final int LABEL_COLOR = 0xfff6f6f6;
    private static final int MUTED_LABEL = 0xffdbdbe4;
    private static final int TAB_SURFACE = 0xff18181c;
    private final int selectedTabColor, selectedIconColor;
    private final GagEmojiCatalog catalog;
    private final List<GagEmojiCatalog.Group> groups;
    private final GagEmojiUsage usage;
    private final BooleanSupplier learning;
    private final Predicate<String> insert;
    private final List<Button> categoryButtons = new ArrayList<>();
    private final LinearLayout browseHeader;
    private final LinearLayout searchHeader;
    private final LinearLayout searchKeys;
    private final TextView queryLabel;
    private final Button clearQuery;
    private final Button searchSpace;
    private final Button deleteKey;
    private final HorizontalScrollView categories;
    private final ListView grid;
    private final Tiles tiles;
    private final int tileSize;
    private final boolean compact;
    private List<GagEmojiCatalog.Entry> frequent;
    private List<GagEmojiCatalog.Entry> searchResults = List.of();
    private String query = "";
    private boolean searching;
    private int browseHeight;
    private int browseRow;
    private int browseTop;
    private int activeCategory = Integer.MIN_VALUE;
    private boolean updateFrequentWhenIdle;

    GagEmojiPicker(Context context, SharedPreferences preferences, GagEmojiCatalog catalog,
            boolean compact, int returnTargetRight, int accent, BooleanSupplier learning, Predicate<String> insert,
            Runnable close, Runnable delete) {
        super(context);
        this.catalog = catalog;
        this.compact = compact;
        selectedTabColor = ColorUtils.compositeColors(
                ColorUtils.setAlphaComponent(accent, Math.max(72, Color.alpha(accent))), TAB_SURFACE);
        selectedIconColor = ColorUtils.calculateContrast(LABEL_COLOR, selectedTabColor) >= 3
                ? LABEL_COLOR : Color.BLACK;
        groups = new ArrayList<>(catalog.groups);
        // Keep standalone modifiers available after the main browsing categories.
        groups.sort(Comparator.comparing(group -> group.name().equals("Component")));
        this.usage = new GagEmojiUsage(preferences, catalog);
        this.learning = learning;
        this.insert = insert;
        tiles = new Tiles();
        tileSize = dp(compact ? 44 : 48);
        setOrientation(VERTICAL);

        browseHeader = new LinearLayout(context);
        browseHeader.setBackgroundColor(TAB_SURFACE);
        Button search = button(context.getString(R.string.gag_emoji_search), 13);
        setStartIcon(search, context.getDrawable(R.drawable.ic_gag_search), 18);
        search.setCompoundDrawablePadding(dp(6));
        search.setPaddingRelative(dp(9), 0, dp(9), 0);
        search.setOnClickListener(view -> setSearching(true));
        setSurface(search, 0xff262630);
        LayoutParams searchSize = new LayoutParams(-2, -1);
        searchSize.setMargins(dp(4), dp(5), dp(4), dp(5));
        browseHeader.addView(search, searchSize);

        categories = new HorizontalScrollView(context);
        categories.setHorizontalScrollBarEnabled(false);
        browseHeader.addView(categories, new LayoutParams(0, -1, 1));
        addView(browseHeader, new LayoutParams(-1, dp(HEADER_HEIGHT)));
        LinearLayout categoryRow = new LinearLayout(context);
        categories.addView(categoryRow, new HorizontalScrollView.LayoutParams(-2, -1));
        addCategory(categoryRow, GagEmojiIcon.Shape.CLOCK,
                context.getString(R.string.gag_emoji_frequently_used), FREQUENT);
        for (int index = 0; index < groups.size(); index++) {
            String label = groups.get(index).name();
            addCategory(categoryRow, GagEmojiIcon.category(label), label, index);
        }

        searchHeader = new LinearLayout(context);
        searchHeader.setBackgroundColor(TAB_SURFACE);
        Button exitSearch = iconButton(new GagEmojiIcon(GagEmojiIcon.Shape.BACK, LABEL_COLOR),
                R.string.gag_emoji_close_search, TAB_WIDTH, () -> setSearching(false));
        searchHeader.addView(exitSearch, new LayoutParams(dp(TAB_WIDTH), -1));
        queryLabel = new TextView(context);
        queryLabel.setTextSize(15);
        queryLabel.setTextColor(MUTED_LABEL);
        queryLabel.setGravity(Gravity.CENTER_VERTICAL);
        queryLabel.setMaxLines(1);
        queryLabel.setEllipsize(TextUtils.TruncateAt.START);
        queryLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        queryLabel.setText(R.string.gag_emoji_search);
        searchHeader.addView(queryLabel, new LayoutParams(0, -1, 1));
        clearQuery = iconButton(new GagEmojiIcon(GagEmojiIcon.Shape.CLEAR, LABEL_COLOR),
                R.string.gag_emoji_clear_search, TAB_WIDTH, () -> updateQuery(""));
        clearQuery.setVisibility(INVISIBLE);
        searchHeader.addView(clearQuery, new LayoutParams(dp(TAB_WIDTH), -1));
        searchHeader.setVisibility(GONE);
        addView(searchHeader, new LayoutParams(-1, dp(HEADER_HEIGHT)));

        frequent = frequentlyUsed();
        grid = new ListView(context);
        grid.setDivider(null);
        grid.setItemsCanFocus(true);
        grid.setPadding(dp(4), 0, dp(4), 0);
        grid.setSelector(new ColorDrawable(Color.TRANSPARENT));
        tiles.rebuild(columnsFor(getResources().getDisplayMetrics().widthPixels));
        grid.setAdapter(tiles);
        addView(grid, new LayoutParams(-1, 0, 1));

        searchKeys = createSearchKeys();
        searchKeys.setVisibility(GONE);
        addView(searchKeys, new LayoutParams(-1, -2));

        LinearLayout footer = new LinearLayout(context);
        footer.setBackgroundColor(TAB_SURFACE);
        Button back = button("ABC", 18);
        back.setContentDescription(context.getString(R.string.gag_emoji_back_to_keyboard));
        back.setOnClickListener(view -> close.run());
        setSurface(back, 0xff262630);
        int returnWidth = Math.max(dp(84), returnTargetRight);
        footer.addView(back, new LayoutParams(returnWidth, -1));
        footer.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = Math.min(returnWidth, Math.max(0, right - left - dp(FOOTER_BUTTON_WIDTH)));
            if (back.getLayoutParams().width != width) {
                ViewGroup.LayoutParams size = back.getLayoutParams();
                size.width = width;
                back.setLayoutParams(size);
            }
        });
        searchSpace = button(context.getString(R.string.gag_emoji_search_space), 13);
        searchSpace.setVisibility(INVISIBLE);
        setSurface(searchSpace, 0xff262630);
        searchSpace.setOnClickListener(view -> appendQuery(" "));
        LayoutParams middle = new LayoutParams(0, -1, 1);
        middle.setMargins(dp(3), dp(4), dp(3), dp(4));
        footer.addView(searchSpace, middle);
        deleteKey = iconButton(context.getDrawable(R.drawable.ic_gag_backspace),
                R.string.gag_keyboard_delete, FOOTER_BUTTON_WIDTH, () -> {
                    if (searching) deleteQueryCharacter();
                    else delete.run();
                });
        footer.addView(deleteKey, new LayoutParams(dp(FOOTER_BUTTON_WIDTH), -1));
        addView(footer, new LayoutParams(-1, dp(HEADER_HEIGHT)));

        grid.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int columns = columnsFor(right - left);
            if (columns != tiles.columns) {
                tiles.rebuild(columns);
                if (hasQuery()) grid.setSelectionFromTop(0, 0);
                else if (searching) grid.setSelectionFromTop(tiles.firstRow[activeCategory + 1], 0);
                else jumpToCategory(activeCategory);
            }
        });
        jumpToCategory(frequent.isEmpty() ? 0 : FREQUENT);
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {
                if (searching || state != SCROLL_STATE_IDLE || !updateFrequentWhenIdle
                        || grid.getChildCount() == 0) return;
                updateFrequentWhenIdle = false;
                int position = grid.getFirstVisiblePosition();
                int top = grid.getChildAt(0).getTop();
                if (refreshFrequent()) grid.setSelectionFromTop(position, top);
            }

            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                if (searching || visible == 0 || first >= tiles.getCount()) return;
                int category = tiles.getItem(first).category();
                if (category == activeCategory) return;
                updateFrequentWhenIdle = category == FREQUENT;
                highlightCategory(category);
            }
        });
    }

    static void bindComma(Button comma, Runnable open) {
        Context context = comma.getContext();
        comma.setContentDescription(context.getText(R.string.gag_keyboard_comma_hint));
        comma.setOnLongClickListener(view -> {
            open.run();
            return true;
        });
        ViewCompat.replaceAccessibilityAction(comma, AccessibilityActionCompat.ACTION_LONG_CLICK,
                context.getText(R.string.gag_emoji_open), (view, arguments) -> {
                    open.run();
                    return true;
                });
    }

    private void addCategory(LinearLayout row, GagEmojiIcon.Shape icon, String label, int category) {
        Button tab = button("", 14);
        setStartIcon(tab, new GagEmojiIcon(icon, LABEL_COLOR), 22);
        tab.setPaddingRelative(dp((TAB_WIDTH - 22) / 2f), 0, 0, 0);
        tab.setContentDescription(label);
        tab.setOnClickListener(view -> {
            if (category == FREQUENT) refreshFrequent();
            jumpToCategory(category);
        });
        categoryButtons.add(tab);
        row.addView(tab, new LayoutParams(dp(TAB_WIDTH), -1));
    }

    private LinearLayout createSearchKeys() {
        LinearLayout keyboard = new LinearLayout(getContext());
        keyboard.setOrientation(VERTICAL);
        keyboard.setBackgroundColor(TAB_SURFACE);
        String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int rowIndex = 0; rowIndex < rows.length; rowIndex++) {
            LinearLayout row = new LinearLayout(getContext());
            keyboard.addView(row, new LayoutParams(-1, dp(compact ? 30 : 36)));
            String letters = rows[rowIndex];
            float inset = (10 - letters.length()) / 2f;
            if (inset > 0) addSearchRowSpacer(row, inset);
            for (int index = 0; index < letters.length(); index++) {
                String letter = letters.substring(index, index + 1);
                Button key = button(letter, 16);
                key.setOnClickListener(view -> appendQuery(letter));
                if (rowIndex == 0) {
                    String digit = Integer.toString((index + 1) % 10);
                    key.setOnLongClickListener(view -> {
                        appendQuery(digit);
                        return true;
                    });
                    ViewCompat.replaceAccessibilityAction(key, AccessibilityActionCompat.ACTION_LONG_CLICK,
                            digit, (view, arguments) -> key.performLongClick());
                }
                setSurface(key, 0xff262630);
                addSearchKey(row, key);
            }
            if (inset > 0) addSearchRowSpacer(row, inset);
        }
        return keyboard;
    }

    private void addSearchKey(LinearLayout row, Button key) {
        LayoutParams size = new LayoutParams(0, -1, 1);
        size.setMargins(dp(2), dp(2), dp(2), dp(2));
        row.addView(key, size);
    }

    private void addSearchRowSpacer(LinearLayout row, float weight) {
        row.addView(new View(getContext()), new LayoutParams(0, -1, weight));
    }

    private void setSearching(boolean open) {
        if (searching == open) return;
        if (open) {
            browseRow = grid.getFirstVisiblePosition();
            browseTop = grid.getChildCount() == 0 ? 0 : grid.getChildAt(0).getTop();
        } else {
            updateQuery("");
        }
        searching = open;
        browseHeader.setVisibility(open ? GONE : VISIBLE);
        searchHeader.setVisibility(open ? VISIBLE : GONE);
        searchKeys.setVisibility(open ? VISIBLE : GONE);
        searchSpace.setVisibility(open ? VISIBLE : INVISIBLE);
        deleteKey.setContentDescription(getContext().getText(open
                ? R.string.gag_emoji_delete_search_character : R.string.gag_keyboard_delete));
        if (compact && getLayoutParams() != null && getLayoutParams().height > 0) {
            ViewGroup.LayoutParams size = getLayoutParams();
            if (open) browseHeight = size.height;
            size.height = open ? browseHeight + dp(56) : browseHeight;
            setLayoutParams(size);
        }
        if (!open) grid.setSelectionFromTop(browseRow, browseTop);
    }

    boolean handleSearchKey(KeyEvent event) {
        if (!searching) return false;
        int key = event.getKeyCode();
        int character = event.getUnicodeChar();
        boolean printable = character > 0 && Character.isValidCodePoint(character)
                && !Character.isISOControl(character);
        if (event.isCtrlPressed() || event.isMetaPressed()) return true;
        boolean delete = key == KeyEvent.KEYCODE_DEL || key == KeyEvent.KEYCODE_FORWARD_DEL;
        if (!delete && key != KeyEvent.KEYCODE_ENTER && key != KeyEvent.KEYCODE_NUMPAD_ENTER && !printable)
            return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (delete) deleteQueryCharacter();
            else if (printable) appendQuery(new String(Character.toChars(character)));
        }
        return true;
    }

    private void appendQuery(String value) {
        if (query.length() + value.length() <= 64) updateQuery(query + value);
    }

    private void deleteQueryCharacter() {
        if (!query.isEmpty()) updateQuery(query.substring(0, query.offsetByCodePoints(query.length(), -1)));
    }

    private boolean hasQuery() {
        return !query.trim().isEmpty();
    }

    private void updateQuery(String value) {
        if (query.equals(value)) return;
        boolean previousResults = hasQuery();
        query = value;
        queryLabel.setText(query.isEmpty() ? getContext().getText(R.string.gag_emoji_search) : query);
        queryLabel.setTextColor(query.isEmpty() ? MUTED_LABEL : LABEL_COLOR);
        clearQuery.setVisibility(query.isEmpty() ? INVISIBLE : VISIBLE);
        if (!previousResults && !hasQuery()) return;
        searchResults = catalog.search(query);
        tiles.rebuild(tiles.columns);
        if (hasQuery()) grid.setSelectionFromTop(0, 0);
        else grid.setSelectionFromTop(browseRow, browseTop);
    }

    private List<GagEmojiCatalog.Entry> frequentlyUsed() {
        return learning.getAsBoolean() ? usage.frequentlyUsed() : List.of();
    }

    private int columnsFor(int width) {
        return Math.max(1, (width - grid.getPaddingLeft() - grid.getPaddingRight()) / tileSize);
    }

    private List<GagEmojiCatalog.Entry> entries(int category) {
        if (category == SEARCH_RESULTS) return searchResults;
        return category == FREQUENT ? frequent : groups.get(category).entries();
    }

    private boolean refreshFrequent() {
        List<GagEmojiCatalog.Entry> updated = frequentlyUsed();
        if (updated.equals(frequent)) return false;
        frequent = updated;
        tiles.rebuild(tiles.columns);
        return true;
    }

    private void jumpToCategory(int category) {
        updateFrequentWhenIdle = false;
        highlightCategory(category);
        grid.setSelectionFromTop(tiles.firstRow[category + 1], 0);
    }

    private void highlightCategory(int category) {
        if (activeCategory == category) return;
        activeCategory = category;
        Button selected = categoryButtons.get(category + 1);
        for (Button tab : categoryButtons) {
            boolean active = tab == selected;
            tab.setSelected(active);
            setSurface(tab, active ? selectedTabColor : Color.TRANSPARENT);
            tab.getCompoundDrawablesRelative()[0].setColorFilter(active
                    ? new android.graphics.PorterDuffColorFilter(selectedIconColor, android.graphics.PorterDuff.Mode.SRC_IN)
                    : null);
        }
        categories.post(() -> {
            if (activeCategory != category) return;
            View row = (View) selected.getParent();
            Rect bounds = new Rect(selected.getLeft(), 0, selected.getRight(), selected.getHeight());
            categories.requestChildRectangleOnScreen(row, bounds, false);
        });
    }

    private void choose(GagEmojiCatalog.Entry emoji) {
        // Keep the visible grid stable for consecutive taps. Rank again on category entry.
        if (insert.test(emoji.sequence()) && learning.getAsBoolean()) usage.record(emoji.sequence());
    }

    private record Row(int category, int kind, int firstEntry) {}

    private final class Tiles extends BaseAdapter {
        private static final int HEADING = 0;
        private static final int EMPTY = 1;
        private static final int EMOJI = 2;
        private final int[] firstRow = new int[groups.size() + 1];
        private final List<Row> rows = new ArrayList<>();
        private int columns;

        private void rebuild(int columns) {
            this.columns = columns;
            rows.clear();
            if (hasQuery()) {
                addEmojiRows(SEARCH_RESULTS);
            } else {
                for (int category = FREQUENT; category < groups.size(); category++) {
                    firstRow[category + 1] = rows.size();
                    rows.add(new Row(category, HEADING, 0));
                    addEmojiRows(category);
                }
            }
            notifyDataSetChanged();
        }

        private void addEmojiRows(int category) {
            List<GagEmojiCatalog.Entry> values = entries(category);
            if (values.isEmpty()) rows.add(new Row(category, EMPTY, 0));
            for (int first = 0; first < values.size(); first += columns)
                rows.add(new Row(category, EMOJI, first));
        }

        @Override public int getCount() { return rows.size(); }
        @Override public Row getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int position) { return getItem(position).kind(); }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Row row = getItem(position);
            if (row.kind() == EMOJI) return emojiRow(row, recycled);
            TextView label = recycled instanceof TextView previous ? previous : new TextView(getContext());
            label.setTextSize(14);
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setPaddingRelative(dp(8), 0, dp(4), 0);
            label.setMaxLines(1);
            label.setEllipsize(TextUtils.TruncateAt.END);
            if (row.kind() == HEADING) {
                label.setText(categoryButtons.get(row.category() + 1).getContentDescription());
                label.setTextColor(MUTED_LABEL);
                label.setLayoutParams(new AbsListView.LayoutParams(-1, dp(32)));
                ViewCompat.setAccessibilityHeading(label, true);
            } else {
                int message = row.category() == SEARCH_RESULTS ? R.string.gag_emoji_search_empty
                        : learning.getAsBoolean() ? R.string.gag_emoji_frequently_used_empty
                        : R.string.gag_emoji_usage_paused;
                label.setText(message);
                label.setTextColor(LABEL_COLOR);
                label.setLayoutParams(new AbsListView.LayoutParams(-1, tileSize));
            }
            return label;
        }

        private View emojiRow(Row row, View recycled) {
            LinearLayout cells = recycled instanceof LinearLayout previous ? previous : new LinearLayout(getContext());
            cells.setLayoutParams(new AbsListView.LayoutParams(-1, tileSize));
            while (cells.getChildCount() > columns) cells.removeViewAt(cells.getChildCount() - 1);
            while (cells.getChildCount() < columns) {
                Button tile = button("", 23);
                setSurface(tile, Color.TRANSPARENT);
                tile.setOnClickListener(view -> choose((GagEmojiCatalog.Entry) view.getTag()));
                cells.addView(tile, new LayoutParams(0, -1, 1));
            }
            List<GagEmojiCatalog.Entry> values = entries(row.category());
            for (int column = 0; column < columns; column++) {
                Button tile = (Button) cells.getChildAt(column);
                int entryIndex = row.firstEntry() + column;
                tile.setVisibility(entryIndex < values.size() ? VISIBLE : INVISIBLE);
                if (entryIndex >= values.size()) continue;
                GagEmojiCatalog.Entry entry = values.get(entryIndex);
                boolean supported = tile.getPaint().hasGlyph(entry.sequence());
                tile.setTag(entry);
                tile.setContentDescription(entry.name());
                tile.setText(supported ? entry.sequence() : entry.name());
                tile.setTextSize(supported ? 23 : 9);
                tile.setMaxLines(supported ? 1 : 4);
            }
            return cells;
        }
    }

    private Button button(String label, int textSize) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setTextColor(LABEL_COLOR);
        button.setTextSize(textSize);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT);
        button.setGravity(Gravity.CENTER);
        button.setMaxLines(1);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        return button;
    }

    private Button iconButton(Drawable icon, int description, int width, Runnable action) {
        Button button = button("", 14);
        setStartIcon(button, icon, 22);
        button.setPaddingRelative(dp((width - 22) / 2f), 0, 0, 0);
        button.setContentDescription(getContext().getText(description));
        button.setOnClickListener(view -> action.run());
        setSurface(button, Color.TRANSPARENT);
        return button;
    }

    private void setStartIcon(Button button, Drawable icon, int size) {
        int pixels = dp(size);
        icon.setBounds(0, 0, pixels, pixels);
        button.setCompoundDrawablesRelative(icon, null, null, null);
    }

    private void setSurface(View view, int color) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(color);
        face.setCornerRadius(dp(9));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(9));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x38ffffff), face, mask));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
