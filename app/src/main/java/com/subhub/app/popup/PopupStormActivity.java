package com.subhub.app.popup;

import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;

import com.subhub.app.R;
import com.subhub.app.configuration.FeatureEditorActivity;
import com.subhub.app.configuration.FeatureEditorSession;
import com.subhub.app.security.ControllerEditMode;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;

/** Standalone Popup Storm editor and this device's preview and media permissions. */
public final class PopupStormActivity extends FeatureEditorActivity {
    private static final String ADVANCED = "popup_advanced_expanded";
    private PopupStormEditorPanel panel;
    private ControllerEditMode editMode;
    private final PopupStormEditorPanel.LocalRequests localRequests =
            new PopupStormEditorPanel.LocalRequests(this, () -> panel);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!FeatureEditorSession.attach(this, "popup", state)) return;
        View root = getLayoutInflater().inflate(R.layout.activity_popup_storm,
                (ViewGroup) findViewById(android.R.id.content), false);
        setContentView(root);
        PrimaryHeader.bindSecondary(root, R.string.popup_title, true);
        PrimaryHeader.backButton(root).setOnClickListener(view -> finish());
        panel = new PopupStormEditorPanel(this, findViewById(R.id.popup_storm_settings),
                state != null && state.getBoolean(ADVANCED), null, localRequests);
        if (!FeatureEditorSession.remote(this)) {
            editMode = ControllerEditMode.bind(this, PrimaryHeader.editLockButton(root),
                    editing -> panel.applyEditState());
        }
        if (!com.subhub.app.people.DummySubPreview.isRequested(getIntent()))
            SubHubNavigation.attachSecondary(this, root, SubHubNavigation.Screen.CENSOR);
        FeatureEditorSession.bind(this, root, "popup", panel::flush);
    }

    @Override protected void onResume() {
        super.onResume();
        if (panel == null) return;
        if (editMode != null) editMode.refresh();
        panel.resume();
        FeatureEditorSession.decorate(this);
        SubHubNavigation.bind(this, findViewById(android.R.id.content), SubHubNavigation.Screen.CENSOR);
    }

    @Override protected void onPause() {
        if (panel != null) panel.pause();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (panel != null) state.putBoolean(ADVANCED, panel.advancedExpanded());
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (panel != null) panel.close();
        super.onDestroy();
    }

}
