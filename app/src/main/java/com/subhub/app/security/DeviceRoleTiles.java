package com.subhub.app.security;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.appcompat.widget.AppCompatCheckBox;
import com.subhub.app.R;
import com.subhub.app.people.PersonUi;
import com.subhub.app.security.DeviceRolePreferences.Mode;

/** Shared independently checked Sub and Dom tiles. The host owns the accepted selection. */
public final class DeviceRoleTiles extends LinearLayout {
    public interface Listener { void requested(Mode role); }

    private final Tile sub;
    private final Tile dom;

    public DeviceRoleTiles(Context context, Listener listener) {
        super(context);
        setOrientation(HORIZONTAL);
        sub = addTile(context, R.string.onboarding_role_sub, R.drawable.ic_nav_censor, "device_role:sub", true);
        dom = addTile(context, R.string.onboarding_role_dom, R.drawable.ic_nav_people, "device_role:dom", false);
        sub.setOnClickListener(view -> request(!sub.isChecked(), dom.isChecked(), listener));
        dom.setOnClickListener(view -> request(sub.isChecked(), !dom.isChecked(), listener));
    }

    public void bind(Mode mode, boolean subEditable, boolean domEditable) {
        boolean subChecked = mode != null && mode != Mode.DOM_ONLY;
        boolean domChecked = mode != null && mode != Mode.SUB_ONLY;
        sub.setChecked(subChecked);
        dom.setChecked(domChecked);
        sub.setEnabled(subEditable && (!subChecked || domChecked));
        dom.setEnabled(domEditable && (!domChecked || subChecked));
    }

    private static void request(boolean sub, boolean dom, Listener listener) {
        if (sub || dom) listener.requested(sub ? (dom ? Mode.BOTH : Mode.SUB_ONLY) : Mode.DOM_ONLY);
    }

    private Tile addTile(Context context, int label, int icon, String tag, boolean first) {
        Tile tile = new Tile(context);
        int padding = getResources().getDimensionPixelSize(R.dimen.ui_tile_padding);
        tile.setTag(tag);
        tile.setText(label);
        tile.setTextSize(TypedValue.COMPLEX_UNIT_PX, getResources().getDimension(R.dimen.ui_text_title));
        tile.setTypeface(null, Typeface.BOLD);
        tile.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {-android.R.attr.state_enabled}, {}},
                new int[]{context.getColor(R.color.text_primary), context.getColor(R.color.text_muted),
                        context.getColor(R.color.text_primary)}));
        tile.setButtonDrawable((Drawable) null);
        tile.setBackgroundResource(R.drawable.bg_device_role_tile);
        tile.setGravity(Gravity.CENTER);
        tile.setMinHeight(PersonUi.dp(context, 108));
        tile.setPadding(padding, padding, padding, padding);
        Drawable symbol = AppCompatResources.getDrawable(context, icon);
        if (symbol != null) {
            symbol = symbol.mutate();
            symbol.setTint(context.getColor(R.color.accent_text));
            int size = PersonUi.dp(context, 36);
            symbol.setBounds(0, 0, size, size);
            tile.setCompoundDrawablesRelative(null, symbol, null, null);
        }
        tile.setCompoundDrawablePadding(PersonUi.dp(context, 6));
        LayoutParams params = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
        if (!first) params.setMarginStart(getResources().getDimensionPixelSize(R.dimen.ui_gap_control));
        addView(tile, params);
        return tile;
    }

    private static final class Tile extends AppCompatCheckBox {
        Tile(Context context) { super(context); }
        @Override public void toggle() { /* The host updates the check after accepting a request. */ }
    }
}
