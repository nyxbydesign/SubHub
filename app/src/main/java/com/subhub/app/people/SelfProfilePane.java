package com.subhub.app.people;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import com.subhub.app.R;
import com.subhub.app.fullaccess.FullAccessGrant;
import com.subhub.app.journal.JournalPreview;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.HardcoreModeManager;
import com.subhub.app.security.SubFeatureControls;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.util.AsyncUiScope;
import java.util.List;

/** One active workspace owns one editable identity; the other role's profile stays separate. */
public final class SelfProfilePane {
    private static final String OWN_PROFILE_READ = "self-profile";
    private final AppCompatActivity activity;
    private final LinearLayout content;
    private final AsyncUiScope data;
    private final Runnable contentReady;
    private long renderedWorkspace = -1;
    private boolean renderedDom;
    private boolean initialContentReady;
    private long settledWorkspace;
    private ProfileInput renderedInput;
    private final SharedPreferences.OnSharedPreferenceChangeListener hardcoreChange = (settings, key) -> {
        if ((key == null || HardcoreModeManager.KEY_REQUESTED.equals(key)) && view().getVisibility() != View.GONE) refresh();
    };

    public SelfProfilePane(AppCompatActivity activity, Runnable contentReady) {
        this.activity = activity;
        this.contentReady = contentReady;
        data = AsyncUiScope.forPage(activity);
        content = PersonUi.column(activity);
        content.setTag("self_profile");
        SharedPreferences settings = activity.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        activity.getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onResume(LifecycleOwner owner) {
                settings.registerOnSharedPreferenceChangeListener(hardcoreChange);
            }
            @Override public void onPause(LifecycleOwner owner) {
                settings.unregisterOnSharedPreferenceChangeListener(hardcoreChange);
            }
        });
    }
    public LinearLayout view() { return content; }
    public boolean initialContentReady() {
        return initialContentReady && settledWorkspace == ControllerPinManager.domWorkspaceRevision();
    }

    public void refresh() {
        boolean dom = DeviceRolePreferences.isDomWorkspace(activity);
        long revision = ControllerPinManager.domWorkspaceRevision();
        if (!ProfileStore.mayEdit(activity, dom)) {
            data.cancel(OWN_PROFILE_READ);
            content.removeAllViews();
            renderedInput = null;
            settleInitialContent(revision);
            return;
        }
        if (renderedWorkspace != revision || renderedDom != dom) {
            content.removeAllViews();
            renderedInput = null;
        }
        if (content.getChildCount() == 0) {
            initialContentReady = false;
            contentReady.run();
        }
        Context app = activity.getApplicationContext();
        ProfileInput previous = renderedInput;
        data.load(OWN_PROFILE_READ, () -> load(app, dom, revision, previous), loaded -> {
            if (canPublish(dom, revision) && loaded != null) render(dom, revision, loaded);
        }, failure -> {
            if (renderedWorkspace != ControllerPinManager.domWorkspaceRevision() || !ProfileStore.mayEdit(activity, dom)) {
                content.removeAllViews();
                renderedInput = null;
            }
            if (canPublish(dom, revision) && content.getChildCount() == 0)
                PersonUi.text(content, activity.getString(R.string.role_person_unavailable), true);
            settleInitialContent(revision);
        });
    }

    private static ProfileProjection load(Context app, boolean dom, long revision, ProfileInput previous) {
        if (revision != ControllerPinManager.domWorkspaceRevision() || !ProfileStore.mayEdit(app, dom))
            throw new SecurityException("Profile workspace unavailable");
        ProfileData profile = dom ? ProfileStore.load(app, true) : ProfileWarmup.loadSelf(app, revision);
        ProfileInput input = new ProfileInput(profile, dom ? List.of() : SubFeatureControls.readOnlyChoices(app),
                dom ? null : deviceAccess(app));
        // The attached Journal preview refreshes its own title if the other inputs stay the same.
        if (input.equals(previous)) return null;
        Bitmap avatar = ProfileImages.decode(profile.avatar);
        JournalPreview.Initial journal = JournalPreview.loadInitial(app, dom, PersonId.LOCAL);
        return new ProfileProjection(input, avatar, journal);
    }

    private static DeviceAccess deviceAccess(Context app) {
        try {
            if (!new HardcoreModeManager(app).isEnabled()) return new DeviceAccess(false, true);
            return new DeviceAccess(FullAccessGrant.isLocallyEnabled(app), false);
        } catch (RuntimeException unavailable) {
            return new DeviceAccess(null, false);
        }
    }

    private void settleInitialContent(long revision) {
        initialContentReady = true;
        settledWorkspace = revision;
        content.requestLayout();
        contentReady.run();
    }

    private boolean canPublish(boolean dom, long revision) {
        return content.isAttachedToWindow() && content.getVisibility() != View.GONE && !activity.isFinishing()
                && revision == ControllerPinManager.domWorkspaceRevision() && ProfileStore.mayEdit(activity, dom);
    }

    private record DeviceAccess(Boolean enabled, boolean requiresHardcore) {}
    private record ProfileInput(ProfileData profile, List<Boolean> choices, DeviceAccess deviceAccess) {}
    private record ProfileProjection(ProfileInput input, Bitmap avatar, JournalPreview.Initial journal) {}

    private void render(boolean dom, long revision, ProfileProjection projection) {
        renderedWorkspace = revision;
        renderedDom = dom;
        renderedInput = projection.input();
        content.removeAllViews();
        LinearLayout hero = PersonUi.card(content);
        hero.setBackgroundResource(R.drawable.bg_home_composition_person);
        hero.setTag(dom ? "self_profile:dom" : "self_profile:sub");
        hero.addView(ProfilePreview.own(activity, renderedInput.profile(), dom, projection.avatar()),
                new LinearLayout.LayoutParams(-1, -2));
        if (!dom) {
            LinearLayout features = PersonUi.column(activity); features.setTag("self_profile_features");
            hero.addView(features, new LinearLayout.LayoutParams(-1, -2));
            DeviceAccess deviceAccess = renderedInput.deviceAccess();
            SubFeatureControls.bindReadOnly(activity, features, renderedInput.choices(), deviceAccess.enabled(),
                    deviceAccess.requiresHardcore());
        }
        JournalPreview.add(hero, dom, PersonId.LOCAL,
                () -> com.subhub.app.journal.JournalRoutes.own(activity, dom), projection.journal());
        TextView edit = PersonUi.action(hero, R.string.profile_edit, () -> {
            if (ProfileStore.mayEdit(activity, dom)) activity.startActivity(new Intent(activity, ProfileEditorActivity.class)
                    .putExtra(ProfileEditorActivity.EXTRA_DOM, dom));
        }, false); edit.setTag("profile_edit"); edit.setBackground(null); edit.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        edit.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_journal_edit, 0, 0, 0);
        edit.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(activity.getColor(R.color.accent_text)));
        edit.setCompoundDrawablePadding(PersonUi.dp(activity, 8)); edit.setPadding(0, 0, 0, 0);
        settleInitialContent(revision);
    }
}
