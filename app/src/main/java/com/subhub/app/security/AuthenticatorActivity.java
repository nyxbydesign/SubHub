package com.subhub.app.security;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import com.subhub.app.R;
import com.subhub.app.util.PreferencePage;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;

/** Opens pairing or the current remote keyholder. */
public final class AuthenticatorActivity extends PreferencePage {
    private static final String FROM_SETTINGS = "keyholder_from_settings";
    private KeyholderSetupView setup;

    public static Intent settingsIntent(Context context) {
        return new Intent(context, AuthenticatorActivity.class).putExtra(FROM_SETTINGS, true);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        page(R.string.keyholder_home_title);
        PrimaryHeader.editLockButton(page).setVisibility(View.GONE);
        setup = new KeyholderSetupView(this);
        page.addView(setup, new android.widget.LinearLayout.LayoutParams(-1, -2));
        if (getIntent().getBooleanExtra(FROM_SETTINGS, false))
            SubHubNavigation.attachSecondary(this, (View) page.getParent(), SubHubNavigation.Screen.SETTINGS);
    }

    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra(FROM_SETTINGS, false)) {
            PrimaryHeader.bindSecondary(page, R.string.keyholder_home_title, false);
            SubHubNavigation.bind(this, findViewById(android.R.id.content), SubHubNavigation.Screen.SETTINGS);
        }
        if (setup != null) setup.refresh();
    }
}
