package com.subhub.app.atmosphere;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.AppCompatButton;
import androidx.appcompat.widget.AppCompatEditText;
import androidx.core.content.ContextCompat;
import com.subhub.app.R;
import com.subhub.app.util.StateToggle;
import com.subhub.app.util.ColorPickerDialog;
import com.subhub.app.util.ThemedDialogs;
import com.subhub.app.util.UiIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static com.subhub.app.atmosphere.KeyboardOptions.Number.*;
import static com.subhub.app.atmosphere.KeyboardOptions.Shade.*;
import static com.subhub.app.atmosphere.KeyboardOptions.Toggle.*;

/** User-local controls, separate from the paired Gag contract. */
final class KeyboardSettingsPanel {
    private final Context context;
    private final LinearLayout host;
    private final KeyboardPreferences settings;
    private final BooleanSupplier mayEdit;
    private final LinearLayout preview;
    private final Bitmap artwork;
    private final List<Runnable> refreshers = new ArrayList<>();
    private boolean refreshing;
    private boolean previewQueued;
    private final LinearLayout[] pages = new LinearLayout[3];
    private final AppCompatButton[] tabs = new AppCompatButton[3];
    private int selectedTab;
    private Boolean previewLandscape;

    int selectedTab() { return selectedTab; }

    KeyboardSettingsPanel(LinearLayout host, View tools, BooleanSupplier mayEdit, int tab) {
        this.host = host;
        context = host.getContext();
        settings = new KeyboardPreferences(context);
        this.mayEdit = mayEdit;
        artwork = BitmapFactory.decodeResource(context.getResources(), R.drawable.bg_gag_keyboard);
        host.setSaveFromParentEnabled(false);

        LinearLayout previewCard = section(R.string.keyboard_preview, R.string.keyboard_preview_detail);
        preview = new LinearLayout(context);
        preview.setOrientation(LinearLayout.VERTICAL);
        preview.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        previewCard.setBackgroundResource(R.drawable.bg_header_card);
        addSpaced(previewCard, preview, 10);
        AppCompatEditText sample = input(previewCard);
        sample.setHint(R.string.keyboard_try_here);
        sample.setSingleLine(true);
        sample.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        sample.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        sample.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        sample.setSaveEnabled(false);
        addSpaced(previewCard, sample, 8);

        createTabs();
        LinearLayout typing = group(pages[0], R.string.keyboard_typing, R.string.keyboard_typing_detail);
        choices(typing, LANGUAGE, R.string.keyboard_languages, new int[]{
                R.string.keyboard_language_both, R.string.keyboard_language_en, R.string.keyboard_language_de});
        toggle(typing, SUGGESTIONS, R.string.keyboard_suggestions);
        StateToggle clipboard = toggle(typing, CLIPBOARD, R.string.keyboard_clipboard);
        StateToggle shortcut = toggle(typing, CLIPBOARD_SHORTCUT, R.string.keyboard_clipboard_shortcut);
        refreshers.add(() -> shortcut.setEnabled(clipboard.isChecked()));
        toggle(typing, NUMBER_ROW, R.string.keyboard_number_row);
        toggle(typing, SYMBOL_HINTS, R.string.keyboard_symbol_hints);
        toggle(typing, KEY_PREVIEW, R.string.keyboard_key_preview);
        toggle(typing, HAPTICS, R.string.keyboard_haptics);
        ((android.view.ViewGroup) tools.getParent()).removeView(tools);
        addSpaced(pages[0], tools, 10);

        LinearLayout size = group(pages[1], R.string.keyboard_layout_general, 0);
        slider(size, WIDTH, R.string.keyboard_width, R.string.keyboard_width_hint, R.string.keyboard_percent);
        slider(size, LABEL_SIZE, R.string.keyboard_label_size, R.string.keyboard_label_size_hint, R.string.keyboard_percent);
        slider(size, HORIZONTAL_GAP, R.string.keyboard_horizontal_gap, R.string.keyboard_horizontal_gap_hint, R.string.keyboard_dp);
        slider(size, KEY_RADIUS, R.string.keyboard_key_radius, R.string.keyboard_key_radius_hint, R.string.keyboard_dp);
        slider(size, ACTION_RADIUS, R.string.keyboard_action_radius, R.string.keyboard_key_radius_hint, R.string.keyboard_dp);

        LinearLayout dimensions = group(pages[1], R.string.keyboard_orientation, 0);
        LinearLayout orientation = new LinearLayout(context);
        orientation.setBaselineAligned(false);
        addSpaced(dimensions, orientation, 7);
        AppCompatButton portraitButton = segment(orientation, R.string.keyboard_portrait, false);
        AppCompatButton landscapeButton = segment(orientation, R.string.keyboard_landscape, true);
        LinearLayout portrait = column();
        dimensions.addView(portrait, fullWidth());
        slider(portrait, PORTRAIT_HEIGHT, R.string.keyboard_key_height, R.string.keyboard_key_height_hint, R.string.keyboard_dp);
        slider(portrait, PORTRAIT_GAP, R.string.keyboard_vertical_gap, R.string.keyboard_vertical_gap_hint, R.string.keyboard_dp);
        slider(portrait, PORTRAIT_PADDING, R.string.keyboard_bottom_padding, R.string.keyboard_bottom_padding_hint, R.string.keyboard_dp);

        LinearLayout landscape = column();
        dimensions.addView(landscape, fullWidth());
        slider(landscape, LANDSCAPE_HEIGHT, R.string.keyboard_key_height, R.string.keyboard_key_height_hint, R.string.keyboard_dp);
        slider(landscape, LANDSCAPE_GAP, R.string.keyboard_vertical_gap, R.string.keyboard_vertical_gap_hint, R.string.keyboard_dp);
        slider(landscape, LANDSCAPE_PADDING, R.string.keyboard_bottom_padding, R.string.keyboard_bottom_padding_hint, R.string.keyboard_dp);

        java.util.function.Consumer<Boolean> chooseOrientation = isLandscape -> {
            previewLandscape = isLandscape;
            portraitButton.setSelected(!isLandscape);
            landscapeButton.setSelected(isLandscape);
            portrait.setVisibility(isLandscape ? View.GONE : View.VISIBLE);
            landscape.setVisibility(isLandscape ? View.VISIBLE : View.GONE);
            refreshPreview();
        };
        portraitButton.setOnClickListener(v -> chooseOrientation.accept(false));
        landscapeButton.setOnClickListener(v -> chooseOrientation.accept(true));
        chooseOrientation.accept(screenLandscape());

        LinearLayout background = group(pages[2], R.string.keyboard_background_group, 0);
        choices(background, BACKGROUND, R.string.keyboard_background,
                new int[]{R.string.keyboard_artwork, R.string.keyboard_solid, R.string.keyboard_gradient});
        color(background, BACKGROUND_TOP, R.string.keyboard_background_color);
        View gradientColor = color(background, BACKGROUND_BOTTOM, R.string.keyboard_background_bottom);
        refreshers.add(() -> gradientColor.setVisibility(
                settings.get(BACKGROUND) == KeyboardOptions.GRADIENT ? View.VISIBLE : View.GONE));
        LinearLayout artworkControls = column();
        background.addView(artworkControls, fullWidth());
        slider(artworkControls, ARTWORK_OPACITY, R.string.keyboard_opacity, R.string.keyboard_opacity_hint, R.string.keyboard_percent);
        slider(artworkControls, ARTWORK_SCALE, R.string.keyboard_artwork_scale, R.string.keyboard_artwork_scale_hint, R.string.keyboard_percent);
        slider(artworkControls, ARTWORK_OFFSET, R.string.keyboard_artwork_offset, R.string.keyboard_artwork_offset_hint, R.string.keyboard_percent);
        refreshers.add(() -> artworkControls.setVisibility(
                settings.get(BACKGROUND) == KeyboardOptions.ARTWORK ? View.VISIBLE : View.GONE));
        LinearLayout keys = group(pages[2], R.string.keyboard_key_colors, 0);
        color(keys, LETTER, R.string.keyboard_letter_color);
        color(keys, MODIFIER, R.string.keyboard_modifier_color);
        color(keys, ACTION, R.string.keyboard_action_color);
        color(keys, LABEL, R.string.keyboard_label_color);
        color(keys, HINT, R.string.keyboard_hint_color);

        AppCompatButton reset = button(R.string.keyboard_reset);
        addSpaced(pages[2], reset, 10);
        reset.setOnClickListener(v -> {
            if (!mayEdit.getAsBoolean()) return;
            ThemedDialogs.builder(context).setTitle(R.string.keyboard_reset)
                    .setMessage(R.string.keyboard_reset_detail)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.keyboard_reset, (d, w) -> {
                        if (mayEdit.getAsBoolean()) { settings.reset(); refresh(); }
                    }).show();
        });
        selectTab(tab);
        refresh();
    }

    private LinearLayout section(int title, int detail) {
        return group(host, title, detail);
    }

    private LinearLayout group(LinearLayout parent, int title, int detail) {
        LinearLayout card = column();
        card.setBackgroundResource(R.drawable.bg_card);
        UiIdentity.cardPadding(card);
        addSpaced(parent, card, 10);
        TextView heading = label();
        heading.setText(title);
        UiIdentity.textSize(heading, R.dimen.ui_text_section);
        heading.setTextColor(context.getColor(R.color.text_primary));
        heading.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
        card.addView(heading, fullWidth());
        if (detail != 0) {
            TextView subtitle = label();
            subtitle.setTextColor(ContextCompat.getColor(context, R.color.text_secondary));
            subtitle.setText(detail);
            addSpaced(card, subtitle, 4);
        }
        return card;
    }

    private void createTabs() {
        LinearLayout strip = new LinearLayout(context);
        strip.setBaselineAligned(false);
        addSpaced(host, strip, 10);
        int[] names = {R.string.keyboard_typing, R.string.keyboard_layout_tab, R.string.keyboard_appearance};
        for (int i = 0; i < tabs.length; i++) {
            AppCompatButton tab = segment(strip, names[i], i > 0);
            tabs[i] = tab;
            tab.setTag("keyboard_tab:" + i);
            int index = i;
            tab.setOnClickListener(v -> selectTab(index));
        }
        for (int i = 0; i < pages.length; i++) {
            pages[i] = column();
            host.addView(pages[i], fullWidth());
        }
    }

    private AppCompatButton segment(LinearLayout strip, int title, boolean gap) {
        AppCompatButton button = (AppCompatButton) LayoutInflater.from(context)
                .inflate(R.layout.view_keyboard_settings_tab, strip, false);
        button.setText(title);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (gap) params.setMarginStart(dp(4));
        strip.addView(button, params);
        return button;
    }

    private void selectTab(int index) {
        selectedTab = Math.max(0, Math.min(index, pages.length - 1));
        for (int i = 0; i < pages.length; i++) {
            tabs[i].setSelected(i == selectedTab);
            pages[i].setVisibility(i == selectedTab ? View.VISIBLE : View.GONE);
        }
        refreshPreview();
    }

    private StateToggle toggle(LinearLayout card, KeyboardOptions.Toggle option, int title) {
        StateToggle view = new StateToggle(context);
        view.setText(title);
        card.addView(view, fullWidth());
        view.setOnCheckedChangeListener((button, checked) -> {
            if (!refreshing && mayEdit.getAsBoolean()) { settings.set(option, checked); refresh(); }
        });
        refreshers.add(() -> view.setChecked(settings.get(option)));
        return view;
    }

    private void choices(LinearLayout card, KeyboardOptions.Number option, int title, int[] labels) {
        TextView titleView = label();
        titleView.setText(title);
        addSpaced(card, titleView, 8);
        AppCompatButton button = button(labels[settings.get(option)]);
        titleView.setLabelFor(View.generateViewId());
        button.setId(titleView.getLabelFor());
        card.addView(button, fullWidth());
        CharSequence[] alternatives = new CharSequence[labels.length];
        for (int i = 0; i < labels.length; i++) alternatives[i] = context.getText(labels[i]);
        refreshers.add(() -> button.setText(labels[settings.get(option)]));
        button.setOnClickListener(v -> {
            if (!mayEdit.getAsBoolean()) return;
            ThemedDialogs.builder(context).setTitle(title)
                    .setSingleChoiceItems(alternatives, settings.get(option), (dialog, position) -> {
                        dialog.dismiss();
                        if (mayEdit.getAsBoolean()) { settings.set(option, position); refresh(); }
                    }).setNegativeButton(android.R.string.cancel, null).show();
        });
    }

    private void slider(LinearLayout card, KeyboardOptions.Number option, int title, int hint, int format) {
        LinearLayout control = column();
        addSpaced(card, control, 7);
        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBaselineAligned(false);
        control.addView(header, fullWidth());
        LinearLayout copy = column();
        LinearLayout.LayoutParams copySize = new LinearLayout.LayoutParams(0, -2, 1);
        copySize.setMarginEnd(dp(8));
        header.addView(copy, copySize);
        TextView name = label();
        name.setText(title);
        name.setTextColor(context.getColor(R.color.text_primary));
        UiIdentity.textSize(name, R.dimen.ui_text_row_title);
        copy.addView(name, fullWidth());
        TextView detail = label();
        detail.setText(hint);
        UiIdentity.textSize(detail, R.dimen.ui_text_label);
        copy.addView(detail, fullWidth());

        AppCompatButton valueButton = button(title);
        valueButton.setTag("keyboard_value:" + option.name());
        header.addView(valueButton, new LinearLayout.LayoutParams(-2, -2));
        valueButton.setOnClickListener(v -> editNumber(option, title, hint, format));

        SeekBar seek = new SeekBar(context);
        seek.setId(View.generateViewId());
        seek.setTag("keyboard_slider:" + option.name());
        seek.setMax(option.max - option.min);
        seek.setKeyProgressIncrement(1);
        seek.setMinimumHeight(dp(48));
        seek.setPaddingRelative(dp(8), 0, dp(8), 0);
        seek.setProgressTintList(ColorStateList.valueOf(context.getColor(R.color.accent)));
        seek.setThumbTintList(ColorStateList.valueOf(context.getColor(R.color.accent_text)));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(context.getColor(R.color.outline_default)));
        name.setLabelFor(seek.getId());
        control.addView(seek, fullWidth());

        LinearLayout scale = new LinearLayout(context);
        scale.setPaddingRelative(dp(2), 0, dp(2), 0);
        control.addView(scale, fullWidth());
        addScaleLabel(scale, context.getString(format, option.min), Gravity.START);
        addScaleLabel(scale, context.getString(R.string.keyboard_default_value, context.getString(format, option.initial)),
                Gravity.CENTER);
        addScaleLabel(scale, context.getString(format, option.max), Gravity.END);
        scale.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        refreshers.add(() -> {
            int value = settings.get(option);
            seek.setProgress(value - option.min);
            renderValue(valueButton, seek, title, format, option, value);
        });
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || refreshing || !mayEdit.getAsBoolean()) return;
                int value = progress + option.min;
                settings.set(option, value);
                renderValue(valueButton, seek, title, format, option, value);
                if (!previewQueued) {
                    previewQueued = true;
                    preview.postOnAnimation(() -> {
                        previewQueued = false;
                        refreshPreview();
                    });
                }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
    }

    private void addScaleLabel(LinearLayout scale, CharSequence text, int gravity) {
        TextView caption = label();
        caption.setGravity(gravity);
        caption.setText(text);
        UiIdentity.textSize(caption, R.dimen.ui_text_caption);
        scale.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void renderValue(AppCompatButton button, SeekBar seek, int title, int format,
            KeyboardOptions.Number option, int value) {
        String formatted = context.getString(format, value);
        button.setText(formatted);
        button.setContentDescription(context.getString(R.string.keyboard_edit_value, context.getText(title), formatted));
        androidx.core.view.ViewCompat.setStateDescription(seek, context.getString(R.string.keyboard_value_range,
                formatted, context.getString(format, option.min), context.getString(format, option.max)));
    }

    private void editNumber(KeyboardOptions.Number option, int title, int hint, int format) {
        if (!mayEdit.getAsBoolean()) return;
        LinearLayout body = ThemedDialogs.formPanel(context);
        TextView range = label();
        range.setText(context.getString(R.string.keyboard_number_prompt, context.getText(hint),
                context.getString(format, option.min), context.getString(format, option.max)));
        body.addView(range, fullWidth());
        AppCompatEditText input = input(body);
        input.setTag("keyboard_precise_input");
        input.setId(View.generateViewId());
        range.setLabelFor(input.getId());
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setText(context.getString(R.string.keyboard_number_only, settings.get(option)));
        input.setSelectAllOnFocus(true);
        addSpaced(body, input, 8);
        AlertDialog dialog = ThemedDialogs.builder(context).setTitle(title).setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.keyboard_default, (d, w) -> applyNumber(option, option.initial))
                .setPositiveButton(R.string.keyboard_save, null).create();
        Runnable save = () -> {
            if (!mayEdit.getAsBoolean()) { dialog.dismiss(); return; }
            try {
                int value = option.parseExact(String.valueOf(input.getText()));
                applyNumber(option, value);
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) {
                input.setError(context.getString(R.string.keyboard_number_invalid,
                        context.getString(format, option.min), context.getString(format, option.max)));
            }
        };
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> save.run()));
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            save.run();
            return true;
        });
        dialog.show();
    }

    private void applyNumber(KeyboardOptions.Number option, int value) {
        if (mayEdit.getAsBoolean()) { settings.set(option, value); refresh(); }
    }

    private View color(LinearLayout card, KeyboardOptions.Shade option, int title) {
        AppCompatButton button = button(title);
        button.setTag("keyboard_color:" + option.name());
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        addSpaced(card, button, 5);
        refreshers.add(() -> {
            int color = settings.get(option);
            GradientDrawable swatch = new GradientDrawable();
            swatch.setColor(color);
            swatch.setCornerRadius(dp(7));
            swatch.setStroke(dp(1), context.getColor(R.color.outline_default));
            swatch.setBounds(0, 0, dp(23), dp(23));
            button.setCompoundDrawablePadding(dp(9));
            button.setCompoundDrawablesRelative(swatch, null, null, null);
        });
        button.setOnClickListener(view -> {
            if (!mayEdit.getAsBoolean()) return;
            ColorPickerDialog.show(context, context.getString(title), settings.get(option), option.transparency, color -> {
                if (mayEdit.getAsBoolean()) { settings.set(option, color); refresh(); }
            });
        });
        return button;
    }

    void refresh() {
        refreshing = true;
        try { for (Runnable restore : refreshers) restore.run(); }
        finally { refreshing = false; }
        refreshPreview();
    }

    private boolean screenLandscape() {
        return context.getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    private void refreshPreview() {
        boolean landscape = selectedTab == 1 && previewLandscape != null ? previewLandscape : screenLandscape();
        KeyboardAppearance style = new KeyboardAppearance(context, settings, landscape);
        preview.removeAllViews();
        preview.setBackground(style.backdrop(artwork));
        preview.setPadding(dp(2), dp(3), dp(2), Math.round(style.verticalPadding() * .6f));
        preview.setGravity(Gravity.CENTER_HORIZONTAL);
        int rowHeight = Math.round(style.keyHeight() * .60f);
        LinearLayout keys = new LinearLayout(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getSize(widthSpec);
                super.onMeasure(MeasureSpec.makeMeasureSpec(
                        Math.round(available * settings.get(WIDTH) / 100f), MeasureSpec.EXACTLY), heightSpec);
            }
        };
        keys.setOrientation(LinearLayout.VERTICAL);
        keys.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        preview.addView(keys, fullWidth());
        if (settings.get(SUGGESTIONS) || settings.get(CLIPBOARD)) {
            LinearLayout row = previewRow(keys, dp(26));
            if (settings.get(CLIPBOARD)) previewKey(style, row, "▤", MODIFIER, .55f, 13);
            if (settings.get(SUGGESTIONS)) {
                previewKey(style, row, context.getString(R.string.keyboard_preview_word_one), MODIFIER, 1, 11);
                previewKey(style, row, context.getString(R.string.keyboard_preview_word_two), MODIFIER, 1, 11);
                previewKey(style, row, context.getString(R.string.keyboard_preview_word_three), MODIFIER, 1, 11);
            } else {
                row.addView(new View(context), new LinearLayout.LayoutParams(0, -1, 3));
            }
            if (settings.get(CLIPBOARD) && settings.get(CLIPBOARD_SHORTCUT))
                previewKey(style, row, "…", MODIFIER, .55f, 13);
        }
        if (settings.get(NUMBER_ROW)) {
            LinearLayout row = previewRow(keys, rowHeight);
            for (char key : "1234567890".toCharArray())
                previewKey(style, row, String.valueOf(key), LETTER, 1, 13);
        }
        for (String line : KeyboardOptions.letterRows(settings.get(LANGUAGE))) {
            LinearLayout row = previewRow(keys, rowHeight);
            for (char key : line.toCharArray()) previewKey(style, row, String.valueOf(key), LETTER, 1, 16);
        }
        LinearLayout bottom = previewRow(keys, rowHeight);
        previewKey(style, bottom, "?123", MODIFIER, 1.5f, 11);
        previewKey(style, bottom, switch (settings.get(LANGUAGE)) {
            case KeyboardOptions.ENGLISH -> context.getString(R.string.keyboard_language_en_badge);
            case KeyboardOptions.GERMAN -> context.getString(R.string.keyboard_language_de_badge);
            default -> context.getString(R.string.gag_keyboard_language);
        }, LETTER, 5, 11);
        previewKey(style, bottom, "↵", ACTION, 1.5f, 15);
    }

    private LinearLayout previewRow(LinearLayout parent, int height) {
        LinearLayout row = new LinearLayout(context);
        row.setBaselineAligned(false);
        parent.addView(row, new LinearLayout.LayoutParams(-1, height));
        return row;
    }

    private void previewKey(KeyboardAppearance style, LinearLayout row, String caption,
            KeyboardOptions.Shade color, float weight, int textSize) {
        TextView key = label();
        key.setGravity(Gravity.CENTER);
        key.setSingleLine();
        key.setText(caption);
        key.setTextColor(settings.get(LABEL));
        key.setTextSize(style.labelSize(textSize));
        key.setBackground(style.key(settings.get(color), color == ACTION));
        key.setPadding(0, 0, 0, 0);
        row.addView(key, new LinearLayout.LayoutParams(0, -1, weight));
    }

    private TextView label() {
        TextView view = new TextView(context);
        view.setTextColor(ContextCompat.getColor(context, R.color.text_secondary));
        UiIdentity.textSize(view, R.dimen.ui_text_body);
        return view;
    }

    private AppCompatButton button(int text) {
        AppCompatButton button = (AppCompatButton) LayoutInflater.from(context)
                .inflate(R.layout.view_keyboard_settings_action, host, false);
        button.setText(text);
        return button;
    }

    private AppCompatEditText input(LinearLayout parent) {
        return (AppCompatEditText) LayoutInflater.from(context)
                .inflate(R.layout.view_keyboard_settings_input, parent, false);
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }
    private int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    private static LinearLayout.LayoutParams fullWidth() { return new LinearLayout.LayoutParams(-1, -2); }
    private void addSpaced(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams layout = fullWidth();
        layout.topMargin = dp(top);
        parent.addView(view, layout);
    }
}
