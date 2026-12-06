package com.subhub.app.points;

import android.content.Context;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.AppCompatCheckBox;
import androidx.appcompat.widget.AppCompatEditText;

import com.subhub.app.R;
import com.subhub.app.people.PersonUi;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.util.UiIdentity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/** The editor retains typed fields while the latest eligible targets refresh. */
final class PointsItemEditor {
    static final int MAX_POINTS = 1_000_000;
    static final int MAX_REASON = 120;
    static final String CUSTOM_ICON_EDIT = "custom_icon_edit";
    private static final int MAX_MINUTES = 1_440;
    private static final int NUMBER = InputType.TYPE_CLASS_NUMBER;
    private static final int TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;

    private final Context context;
    private final String itemId;
    private final EditText title, description, price;
    private final AppCompatCheckBox approval;
    private final LinearLayout iconRow, effectRow, effectFields;
    private final TextView message, save, archive;
    private final List<String> apps = new ArrayList<>(), features = new ArrayList<>();
    private final BiConsumer<Item, String> saveItem;
    private final Runnable pickImage;
    private ViewState state;
    private EditText minutes;
    private TextView targetLabel;
    private String icon, customIconEdit, duration;
    private boolean busy;
    private Effect effect;
    private AlertDialog choiceDialog;

    PointsItemEditor(LinearLayout parent, ViewState state, Item item, Bundle draft,
            BiConsumer<Item, String> saveItem, Runnable archiveItem, Runnable pickImage) {
        this.context = parent.getContext();
        this.state = state;
        this.saveItem = saveItem;
        this.pickImage = pickImage;
        itemId = draft != null ? draft.getString("id", "") : item != null ? item.id() : "";
        icon = draft != null ? draft.getString("icon", "coins") : item != null ? item.icon() : "coins";
        customIconEdit = draft == null ? null : draft.getString(CUSTOM_ICON_EDIT);
        effect = draft != null ? Effect.valueOf(draft.getString("effect", Effect.CUSTOM.name()))
                : item != null ? item.effect() : Effect.CUSTOM;
        duration = draft != null ? draft.getString("duration", "")
                : item != null && item.minutes() > 0 ? Integer.toString(item.minutes()) : "";
        if (draft != null) {
            List<String> savedApps = draft.getStringArrayList("apps");
            List<String> savedFeatures = draft.getStringArrayList("features");
            if (savedApps != null) apps.addAll(savedApps);
            if (savedFeatures != null) features.addAll(savedFeatures);
        } else if (item != null && effect == Effect.APP_TIME) {
            apps.addAll(item.targets());
        } else if (item != null && effect == Effect.FEATURE_PAUSE) {
            features.addAll(item.targets());
        }

        LinearLayout form = PersonUi.card(parent);
        form.setFocusableInTouchMode(true);
        form.requestFocus();
        title = input(form, R.string.points_item_title, TEXT, 80,
                draft != null ? draft.getString("title", "") : item != null ? item.title() : "");
        description = input(form, R.string.points_item_description, TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, 240,
                draft != null ? draft.getString("description", "") : item != null ? item.description() : "");
        price = input(form, R.string.points_item_price, NUMBER, 7,
                draft != null ? draft.getString("price", "") : item != null ? Integer.toString(item.price()) : "");

        PersonUi.text(form, context.getString(R.string.points_item_icon), false);
        iconRow = addSlot(form);
        renderIcon();
        PersonUi.text(form, context.getString(R.string.points_item_effect), false);
        effectRow = addSlot(form);
        renderEffect();
        effectFields = addSlot(form);
        renderEffectFields();
        approval = new AppCompatCheckBox(context);
        renderApprovalLabel();
        approval.setTextColor(context.getColor(R.color.text_primary));
        UiIdentity.textSize(approval, R.dimen.ui_text_body);
        approval.setMinHeight(PointsViews.dp(parent, 48));
        approval.setChecked(draft != null ? draft.getBoolean("approval", item != null && item.approvalRequired())
                : item != null && item.approvalRequired());
        form.addView(approval, new LinearLayout.LayoutParams(-1, -2));
        message = PersonUi.text(form, "", false);
        message.setVisibility(View.GONE);
        androidx.core.view.ViewCompat.setAccessibilityLiveRegion(message,
                androidx.core.view.ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
        save = PointsViews.action(parent, R.string.points_save_item, this::save, true);
        archive = itemId.isEmpty() ? null : PointsViews.action(parent, R.string.points_archive_item, archiveItem, false);
    }

    private static LinearLayout addSlot(LinearLayout parent) {
        LinearLayout slot = PersonUi.column(parent.getContext());
        parent.addView(slot, new LinearLayout.LayoutParams(-1, -2));
        return slot;
    }

    static EditText input(LinearLayout parent, @StringRes int labelId, int type, int maxLength, String initial) {
        Context context = parent.getContext();
        TextView label = PersonUi.text(parent, context.getString(labelId), false);
        AppCompatEditText input = new AppCompatEditText(context);
        input.setId(View.generateViewId());
        label.setLabelFor(input.getId());
        input.setSingleLine((type & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0);
        input.setInputType(type);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(maxLength) });
        input.setTextColor(context.getColor(R.color.text_primary));
        input.setBackgroundResource(R.drawable.bg_input);
        input.setBackgroundTintList(null);
        int vertical = PointsViews.dp(parent, 11), horizontal = PointsViews.dp(parent, 13);
        input.setPadding(horizontal, vertical, horizontal, vertical);
        input.setMinHeight(PointsViews.dp(parent, 48));
        UiIdentity.textSize(input, R.dimen.ui_text_body);
        input.setText(initial);
        parent.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    static int positive(String raw, int maximum) {
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 && value <= maximum ? value : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    void update(ViewState updated) {
        String before = customIcon();
        state = updated;
        if (!Objects.equals(before, customIcon())) renderIcon();
        renderTargetLabel();
    }

    void busy(boolean busy) {
        if (this.busy == busy) return;
        this.busy = busy;
        save.setEnabled(!busy);
        if (archive != null) archive.setEnabled(!busy);
        renderIcon();
    }

    void setCustomIcon(String encoded) {
        customIconEdit = encoded;
        renderIcon();
    }

    void dismissChoice() {
        if (choiceDialog != null) choiceDialog.dismiss();
        choiceDialog = null;
    }

    Bundle draft() {
        Bundle draft = new Bundle();
        draft.putString("id", itemId);
        draft.putString("title", title.getText().toString());
        draft.putString("description", description.getText().toString());
        draft.putString("price", price.getText().toString());
        draft.putString("icon", icon);
        draft.putString(CUSTOM_ICON_EDIT, customIconEdit);
        draft.putString("effect", effect.name());
        draft.putString("duration", minutes == null ? duration : minutes.getText().toString());
        draft.putBoolean("approval", approval.isChecked());
        draft.putStringArrayList("apps", new ArrayList<>(apps));
        draft.putStringArrayList("features", new ArrayList<>(features));
        return draft;
    }

    private void renderIcon() {
        iconRow.removeAllViews();
        PointsViews.Icon current = PointsViews.icon(icon);
        String custom = customIcon();
        int label = custom.isEmpty() ? current.label() : R.string.points_item_custom_icon;
        choiceRow(iconRow, PointsViews.iconTile(context, icon, custom), context.getString(label),
                busy ? null : this::chooseIcon);
    }

    private String customIcon() {
        return customIconEdit == null ? state.shopIcons().getOrDefault(itemId, "") : customIconEdit;
    }

    private void renderEffect() {
        effectRow.removeAllViews();
        choiceRow(effectRow, 0, context.getString(effectName(effect)), this::chooseEffect);
    }

    private void chooseIcon() {
        LinearLayout choices = PersonUi.column(context);
        int padding = PersonUi.dp(context, 20);
        choices.setPaddingRelative(padding, 0, padding, 0);
        boolean hasCustom = !customIcon().isEmpty();
        choiceRow(choices, 0, context.getString(hasCustom ? R.string.points_replace_icon_image
                : R.string.points_choose_icon_image), () -> {
            dismissChoice();
            pickImage.run();
        });
        if (hasCustom) choiceRow(choices, 0, context.getString(R.string.points_remove_icon_image), () -> {
            setCustomIcon("");
            dismissChoice();
        });
        for (PointsViews.Icon option : PointsViews.ICONS) {
            choiceRow(choices, option.drawable(), context.getString(option.label()), () -> {
                icon = option.key();
                setCustomIcon("");
                dismissChoice();
            });
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        scroll.addView(choices);
        choiceDialog = new AlertDialog.Builder(context).setTitle(R.string.points_item_icon)
                .setView(scroll).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void chooseEffect() {
        Effect[] effects = java.util.Arrays.stream(Effect.values())
                .filter(this::canOffer)
                .toArray(Effect[]::new);
        String[] labels = new String[effects.length];
        for (int i = 0; i < effects.length; i++) labels[i] = context.getString(effectName(effects[i]));
        choiceDialog = new AlertDialog.Builder(context).setTitle(R.string.points_item_effect)
                .setSingleChoiceItems(labels, java.util.Arrays.asList(effects).indexOf(effect), (dialog, index) -> {
                    if (minutes != null) duration = minutes.getText().toString();
                    effect = effects[index];
                    renderEffect();
                    renderEffectFields();
                    renderApprovalLabel();
                    dismissChoice();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private boolean canOffer(Effect option) {
        return switch (option) {
            case SESSION_PAUSE -> state.sessionPauseSupported();
            case APP_TIME -> !state.internalSub() || !state.apps().isEmpty();
            case FEATURE_PAUSE -> !state.internalSub() || !state.features().isEmpty();
            case CUSTOM, TASK_FORGIVENESS, TIMED_EFFECT -> true;
        };
    }

    private void renderApprovalLabel() {
        approval.setText(effect == Effect.TIMED_EFFECT
                ? R.string.points_require_purchase_approval : R.string.points_require_approval);
    }

    private void renderEffectFields() {
        effectFields.removeAllViews();
        targetLabel = null;
        minutes = null;
        if (effect == Effect.APP_TIME || effect == Effect.FEATURE_PAUSE) {
            boolean appTime = effect == Effect.APP_TIME;
            PersonUi.text(effectFields, context.getString(appTime
                    ? R.string.points_item_apps : R.string.points_item_features), false);
            targetLabel = PointsViews.action(effectFields, appTime
                    ? R.string.points_choose_apps : R.string.points_choose_features, this::chooseTargets, false);
            renderTargetLabel();
        }
        if (effect == Effect.SESSION_PAUSE && !state.sessionPauseSupported())
            PersonUi.text(effectFields, context.getString(R.string.points_no_session_pause), false);
        if (timed()) {
            minutes = input(effectFields, effect == Effect.APP_TIME ? R.string.points_item_time_per_app
                    : R.string.points_item_duration, NUMBER, effect == Effect.TIMED_EFFECT ? 6 : 4, duration);
            if (effect == Effect.TIMED_EFFECT) minutes.setTag("points_effect_duration");
        }
        if (effect == Effect.TASK_FORGIVENESS) PersonUi.text(effectFields,
                context.getString(R.string.points_effect_forgive_summary), false);
    }

    private void renderTargetLabel() {
        if (targetLabel == null) return;
        boolean appTime = effect == Effect.APP_TIME;
        List<String> current = appTime ? apps : features;
        Map<String, String> options = appTime ? state.apps() : state.features();
        targetLabel.setText(!current.isEmpty() ? PointsViews.targetNames(context, current, options)
                : context.getString(appTime ? R.string.points_choose_apps : R.string.points_choose_features));
    }

    private void chooseTargets() {
        boolean appTime = effect == Effect.APP_TIME;
        Map<String, String> options = appTime ? state.apps() : state.features();
        List<String> selected = appTime ? apps : features;
        if (options.isEmpty()) {
            showError(appTime ? R.string.points_no_apps : R.string.points_no_features);
            return;
        }
        List<Map.Entry<String, String>> sorted = new ArrayList<>(options.entrySet());
        java.text.Collator collator = java.text.Collator.getInstance(
                context.getResources().getConfiguration().getLocales().get(0));
        sorted.sort((a, b) -> collator.compare(a.getValue(), b.getValue()));
        String[] labels = new String[sorted.size()];
        boolean[] checked = new boolean[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            labels[i] = sorted.get(i).getValue();
            checked[i] = selected.contains(sorted.get(i).getKey());
        }
        choiceDialog = new AlertDialog.Builder(context)
                .setTitle(appTime ? R.string.points_choose_apps : R.string.points_choose_features)
                .setMultiChoiceItems(labels, checked, (dialog, index, enabled) -> checked[index] = enabled)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    selected.clear();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) selected.add(sorted.get(i).getKey());
                    renderTargetLabel();
                    message.setVisibility(View.GONE);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void choiceRow(LinearLayout parent, int drawable, String label, Runnable open) {
        View tile = drawable == 0 ? null : PointsViews.tile(context, drawable);
        choiceRow(parent, tile, label, open);
    }

    private void choiceRow(LinearLayout parent, View tile, String label, Runnable open) {
        LinearLayout row = PointsViews.row(parent, tile, label, "", "", open);
        row.setBackgroundResource(R.drawable.bg_input);
        int inset = PersonUi.dp(context, 12);
        row.setPaddingRelative(inset, row.getPaddingTop(), inset, row.getPaddingBottom());
    }

    private boolean timed() {
        return effect == Effect.APP_TIME || effect == Effect.FEATURE_PAUSE || effect == Effect.SESSION_PAUSE
                || effect == Effect.TIMED_EFFECT;
    }

    private void save() {
        if (effect == Effect.SESSION_PAUSE && !state.sessionPauseSupported()) {
            showError(R.string.points_no_session_pause);
            return;
        }
        String itemTitle = title.getText().toString().trim();
        String itemDescription = description.getText().toString().trim();
        int itemPrice = positive(price.getText().toString(), MAX_POINTS);
        if (itemTitle.isEmpty() || itemDescription.isEmpty() || itemPrice == 0) {
            showError(R.string.points_item_invalid);
            return;
        }
        int maximumMinutes = effect == Effect.TIMED_EFFECT ? PointsRepository.MAX_TIMED_EFFECT_MINUTES : MAX_MINUTES;
        int itemMinutes = timed() ? positive(minutes.getText().toString(), maximumMinutes) : 0;
        if (timed() && itemMinutes == 0) {
            showError(R.string.points_item_duration_invalid, 1, maximumMinutes);
            return;
        }
        List<String> targets = List.of();
        if (effect == Effect.APP_TIME || effect == Effect.FEATURE_PAUSE) {
            boolean appTime = effect == Effect.APP_TIME;
            targets = List.copyOf(appTime ? apps : features);
            Map<String, String> options = appTime ? state.apps() : state.features();
            if (targets.isEmpty() || !options.keySet().containsAll(targets)) {
                showError(R.string.points_item_target_invalid);
                return;
            }
        }
        message.setVisibility(View.GONE);
        saveItem.accept(new Item(itemId, itemTitle, itemDescription, itemPrice, icon, effect, targets, itemMinutes,
                approval.isChecked()), customIconEdit);
    }

    private void showError(@StringRes int resource, Object... args) {
        message.setText(context.getString(resource, args));
        message.setVisibility(View.VISIBLE);
    }

    private static int effectName(Effect effect) {
        return switch (effect) {
            case CUSTOM -> R.string.points_effect_custom;
            case TIMED_EFFECT -> R.string.points_effect_timed;
            case APP_TIME -> R.string.points_effect_app_time;
            case FEATURE_PAUSE -> R.string.points_effect_features;
            case SESSION_PAUSE -> R.string.points_effect_session;
            case TASK_FORGIVENESS -> R.string.points_effect_forgive;
        };
    }
}
