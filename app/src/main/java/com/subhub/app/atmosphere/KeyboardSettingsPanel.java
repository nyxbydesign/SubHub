package com.subhub.app.atmosphere;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    KeyboardSettingsPanel(LinearLayout host, BooleanSupplier mayEdit) {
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
        previewCard.addView(preview, fullWidth());
        AppCompatEditText sample = new AppCompatEditText(context);
        sample.setHint(R.string.keyboard_try_here);
        sample.setSingleLine(true);
        sample.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        sample.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        sample.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        sample.setSaveEnabled(false);
        previewCard.addView(sample, fullWidth());

        LinearLayout typing = section(R.string.keyboard_typing, R.string.keyboard_typing_detail);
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

        LinearLayout size = expandableSection(R.string.keyboard_size);
        slider(size, WIDTH, R.string.keyboard_width, R.string.keyboard_percent);
        slider(size, PORTRAIT_HEIGHT, R.string.keyboard_portrait_height, R.string.keyboard_dp);
        slider(size, LANDSCAPE_HEIGHT, R.string.keyboard_landscape_height, R.string.keyboard_dp);
        slider(size, LABEL_SIZE, R.string.keyboard_label_size, R.string.keyboard_percent);
        slider(size, HORIZONTAL_GAP, R.string.keyboard_horizontal_gap, R.string.keyboard_dp);
        slider(size, PORTRAIT_GAP, R.string.keyboard_portrait_gap, R.string.keyboard_dp);
        slider(size, LANDSCAPE_GAP, R.string.keyboard_landscape_gap, R.string.keyboard_dp);
        slider(size, KEY_RADIUS, R.string.keyboard_key_radius, R.string.keyboard_dp);
        slider(size, ACTION_RADIUS, R.string.keyboard_action_radius, R.string.keyboard_dp);
        slider(size, PORTRAIT_PADDING, R.string.keyboard_portrait_padding, R.string.keyboard_dp);
        slider(size, LANDSCAPE_PADDING, R.string.keyboard_landscape_padding, R.string.keyboard_dp);

        LinearLayout background = expandableSection(R.string.keyboard_appearance);
        choices(background, BACKGROUND, R.string.keyboard_background,
                new int[]{R.string.keyboard_artwork, R.string.keyboard_solid, R.string.keyboard_gradient});
        color(background, BACKGROUND_TOP, R.string.keyboard_background_color);
        View gradientColor = color(background, BACKGROUND_BOTTOM, R.string.keyboard_background_bottom);
        refreshers.add(() -> gradientColor.setVisibility(
                settings.get(BACKGROUND) == KeyboardOptions.GRADIENT ? View.VISIBLE : View.GONE));
        LinearLayout artworkControls = column();
        background.addView(artworkControls, fullWidth());
        slider(artworkControls, ARTWORK_OPACITY, R.string.keyboard_opacity, R.string.keyboard_percent);
        slider(artworkControls, ARTWORK_SCALE, R.string.keyboard_artwork_scale, R.string.keyboard_percent);
        slider(artworkControls, ARTWORK_OFFSET, R.string.keyboard_artwork_offset, R.string.keyboard_percent);
        refreshers.add(() -> artworkControls.setVisibility(
                settings.get(BACKGROUND) == KeyboardOptions.ARTWORK ? View.VISIBLE : View.GONE));
        color(background, LETTER, R.string.keyboard_letter_color);
        color(background, MODIFIER, R.string.keyboard_modifier_color);
        color(background, ACTION, R.string.keyboard_action_color);
        color(background, LABEL, R.string.keyboard_label_color);
        color(background, HINT, R.string.keyboard_hint_color);

        AppCompatButton reset = button(R.string.keyboard_reset);
        addSpaced(host, reset, 12);
        reset.setOnClickListener(v -> {
            if (!mayEdit.getAsBoolean()) return;
            new AlertDialog.Builder(context).setTitle(R.string.keyboard_reset)
                    .setMessage(R.string.keyboard_reset_detail)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.keyboard_reset, (d, w) -> {
                        if (mayEdit.getAsBoolean()) { settings.reset(); refresh(); }
                    }).show();
        });
        refresh();
    }

    private LinearLayout section(int title, int detail) {
        LinearLayout card = column();
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        addSpaced(host, card, 12);
        TextView heading = label();
        heading.setText(title);
        heading.setTextSize(17);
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

    private LinearLayout expandableSection(int title) {
        LinearLayout card = column();
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(16), dp(8), dp(16), dp(8));
        addSpaced(host, card, 12);
        AppCompatButton heading = button(title);
        heading.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
        card.addView(heading, fullWidth());
        LinearLayout content = column();
        content.setVisibility(View.GONE);
        card.addView(content, fullWidth());
        updateSectionHeading(heading, title, false);
        heading.setOnClickListener(v -> {
            boolean open = content.getVisibility() != View.VISIBLE;
            content.setVisibility(open ? View.VISIBLE : View.GONE);
            updateSectionHeading(heading, title, open);
        });
        return content;
    }

    private void updateSectionHeading(AppCompatButton heading, int title, boolean open) {
        heading.setText(context.getString(open ? R.string.keyboard_section_open
                : R.string.keyboard_section_closed, context.getText(title)));
        heading.setContentDescription(context.getString(open ? R.string.keyboard_collapse
                : R.string.keyboard_expand, context.getText(title)));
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
            new AlertDialog.Builder(context).setTitle(title)
                    .setSingleChoiceItems(alternatives, settings.get(option), (dialog, position) -> {
                        dialog.dismiss();
                        if (mayEdit.getAsBoolean()) { settings.set(option, position); refresh(); }
                    }).setNegativeButton(android.R.string.cancel, null).show();
        });
    }

    private void slider(LinearLayout card, KeyboardOptions.Number option, int title, int format) {
        TextView label = label();
        addSpaced(card, label, 6);
        SeekBar seek = new SeekBar(context);
        seek.setId(View.generateViewId());
        seek.setMax(option.max - option.min);
        seek.setKeyProgressIncrement(1);
        seek.setMinimumHeight(dp(40));
        seek.setProgressTintList(ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent_text)));
        seek.setThumbTintList(seek.getProgressTintList());
        label.setLabelFor(seek.getId());
        card.addView(seek, fullWidth());
        refreshers.add(() -> {
            int value = settings.get(option);
            seek.setProgress(value - option.min);
            label.setText(context.getString(R.string.keyboard_setting_value, context.getText(title),
                    context.getString(format, value)));
        });
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || refreshing || !mayEdit.getAsBoolean()) return;
                int value = progress + option.min;
                settings.set(option, value);
                label.setText(context.getString(R.string.keyboard_setting_value, context.getText(title),
                        context.getString(format, value)));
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

    private View color(LinearLayout card, KeyboardOptions.Shade option, int title) {
        AppCompatButton button = button(title);
        addSpaced(card, button, 5);
        refreshers.add(() -> {
            int color = settings.get(option);
            String value = hex(option, color);
            button.setText(context.getString(R.string.keyboard_setting_value, context.getText(title), value));
            GradientDrawable swatch = new GradientDrawable();
            swatch.setColor(color);
            swatch.setCornerRadius(dp(5));
            swatch.setStroke(dp(1), ContextCompat.getColor(context, R.color.text_secondary));
            swatch.setBounds(0, 0, dp(22), dp(22));
            button.setCompoundDrawablePadding(dp(8));
            button.setCompoundDrawablesRelative(swatch, null, null, null);
        });
        button.setOnClickListener(view -> {
            if (!mayEdit.getAsBoolean()) return;
            LinearLayout body = column();
            body.setPadding(dp(24), dp(8), dp(24), 0);
            TextView hint = label();
            hint.setText(option.transparency ? R.string.keyboard_hex_alpha : R.string.keyboard_hex);
            body.addView(hint, fullWidth());
            AppCompatEditText input = new AppCompatEditText(context);
            input.setId(View.generateViewId());
            hint.setLabelFor(input.getId());
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(9)});
            input.setText(hex(option, settings.get(option)));
            input.setSelectAllOnFocus(true);
            body.addView(input, fullWidth());
            AlertDialog dialog = new AlertDialog.Builder(context).setTitle(title).setView(body)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.keyboard_save, null).create();
            dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        if (!mayEdit.getAsBoolean()) { dialog.dismiss(); return; }
                        try {
                            settings.set(option, KeyboardOptions.parseColor(String.valueOf(input.getText()),
                                    option.transparency));
                            dialog.dismiss();
                            refresh();
                        } catch (IllegalArgumentException invalid) {
                            input.setError(context.getString(R.string.keyboard_invalid_hex));
                        }
                    }));
            dialog.show();
        });
        return button;
    }

    private static String hex(KeyboardOptions.Shade option, int color) {
        return option.transparency ? String.format(Locale.ROOT, "#%08X", color)
                : String.format(Locale.ROOT, "#%06X", color & 0x00ffffff);
    }

    void refresh() {
        refreshing = true;
        try { for (Runnable restore : refreshers) restore.run(); }
        finally { refreshing = false; }
        refreshPreview();
    }

    private void refreshPreview() {
        boolean landscape = context.getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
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
        return view;
    }

    private AppCompatButton button(int text) {
        AppCompatButton button = new AppCompatButton(
                new androidx.appcompat.view.ContextThemeWrapper(context, R.style.Widget_SubHub_DefaultButton));
        button.setAllCaps(false);
        button.setText(text);
        return button;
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
