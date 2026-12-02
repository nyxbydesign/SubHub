package com.subhub.app.onboarding;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.people.*;
import com.subhub.app.security.*;
import com.subhub.app.settings.*;
import com.subhub.app.util.*;
import java.util.List;

/** Role-specific setup resumes stable page IDs; replay preserves saved role and feature choices. */
public final class OnboardingActivity extends PreferencePage {
    public static final String REPLAY = "replay";
    private static final String AVATAR_IMPORT = "setup-profile-avatar";
    private int step;
    private boolean replay, roleChosen, censor, limits, wallet;
    private DeviceRolePreferences.Mode selectedRole;
    private List<OnboardingPage> flow;
    private LinearLayout body;
    private boolean resumeRefresh;
    private Bundle profileDraft;
    private EditText profileName, profileGender, profileAge, profileAbout;
    private LinearLayout profilePortrait;
    private boolean profileDom;
    private DeviceRolePreferences.Mode profileRole;
    private boolean avatarPickerDom;
    private String avatarPickerRole;
    private String profileAvatar = "";
    private final ActivityResultLauncher<String> avatarPicker = registerForActivityResult(
            new ActivityResultContracts.GetContent(), this::importProfileAvatar);
    private final ActivityResultLauncher<String> notifications = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), ignored -> render(true));

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        replay = getIntent().getBooleanExtra(REPLAY, false);
        FeatureModuleManager modules = new FeatureModuleManager(this);
        censor = modules.isCensorEnabled(); limits = modules.isLimitsEnabled(); wallet = modules.isWalletEnabled();
        selectedRole = DeviceRolePreferences.get(this);
        flow = OnboardingFlow.pages(selectedRole, !replay);
        SharedPreferences draft = getSharedPreferences("subhub_onboarding", 0);
        if (!replay && state == null && OnboardingState.inProgress(this)) {
            int version = draft.getInt("draft_flow_version", 1);
            String id = version < OnboardingFlow.STABLE_IDS_VERSION
                    ? OnboardingFlow.legacyPage(flow, version, draft.getInt("draft_step", 0))
                    : draft.getString("draft_page", OnboardingFlow.ROLE);
            roleChosen = version < OnboardingFlow.STABLE_IDS_VERSION ? !OnboardingFlow.ROLE.equals(id)
                    : draft.getBoolean("draft_role_chosen", false);
            if (version >= OnboardingFlow.STABLE_IDS_VERSION && !selectedRole.name().equals(draft.getString("draft_role", ""))) {
                id = OnboardingFlow.ROLE; roleChosen = false;
            }
            step = roleChosen ? OnboardingFlow.index(flow, OnboardingFlow.resumePage(flow, id)) : 0;

        }
        if (!replay && !OnboardingState.completed(this)) OnboardingState.begin(this);
        if (state != null) {
            String role = state.getString("role", selectedRole.name());
            try { if (replay) selectedRole = DeviceRolePreferences.Mode.valueOf(role); }
            catch (IllegalArgumentException invalid) { selectedRole = DeviceRolePreferences.get(this); }
            profileDraft = state.getBundle("setup_profile_draft");
            avatarPickerDom = state.getBoolean("setup_avatar_picker_dom");
            avatarPickerRole = state.getString("setup_avatar_picker_role");
            flow = OnboardingFlow.pages(selectedRole, !replay);
            roleChosen = state.getBoolean("role_chosen") && (replay || selectedRole.name().equals(role));
            step = roleChosen ? OnboardingFlow.index(flow, OnboardingFlow.resumePage(flow, state.getString("page", OnboardingFlow.ROLE))) : 0;

        }
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { back(); }
        });
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        if (resumeRefresh && body != null) {
            if (!replay && selectedRole != DeviceRolePreferences.get(this)) {
                selectedRole = DeviceRolePreferences.get(this); flow = OnboardingFlow.pages(selectedRole, true);
                step = 0; roleChosen = false;
            }
            render(true);
        }
        resumeRefresh = false;
    }
    @Override protected void onPause() { saveDraft(); resumeRefresh = true; super.onPause(); }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("role", selectedRole.name()); state.putBoolean("role_chosen", roleChosen);
        state.putString("page", OnboardingFlow.pageId(flow, step));
        rememberProfile();
        state.putBundle("setup_profile_draft", profileDraft);
        state.putBoolean("setup_avatar_picker_dom", avatarPickerDom);
        state.putString("setup_avatar_picker_role", avatarPickerRole);
        super.onSaveInstanceState(state);
    }

    private void back() {
        if (step > 0) { step--; render(); }
        else finish();
    }

    private void render() { render(false); }
    private void render(boolean preserveScroll) {
        if (isFinishing() || isDestroyed()) return;
        ScrollView prior = findViewById(R.id.tour_scroll);
        int scroll = preserveScroll && prior != null ? prior.getScrollY() : 0;
        rememberProfile();
        profileName = null;
        profilePortrait = null;
        step = Math.max(0, Math.min(flow.size(), step));
        saveDraft();
        setContentView(R.layout.activity_onboarding); page = findViewById(R.id.tour_content); body = page;
        PrimaryHeader.bindSecondary(findViewById(android.R.id.content), R.string.tour_title, false);
        findViewById(R.id.header_role_badge).setVisibility(View.GONE);
        PrimaryHeader.backButton(findViewById(android.R.id.content)).setOnClickListener(v -> back());
        LinearLayout progress = findViewById(R.id.tour_steps);
        TextView count = findViewById(R.id.tour_progress);
        ((View) progress.getParent()).setVisibility(step == 0 ? View.GONE : View.VISIBLE);
        if (step > 0) {
            count.setText(atProfile() ? getString(R.string.onboarding_profile_final_step)
                    : getString(R.string.tour_progress, step, flow.size()));
            for (int i = 0; i < flow.size(); i++) {
                View segment = new View(this);
                segment.setBackgroundResource(i < step ? R.drawable.bg_primary_button : R.drawable.bg_outline_button);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(4), 1);
                params.setMargins(dp(2), 0, dp(2), 0); progress.addView(segment, params);
            }
        }
        if (step == 0) chooseRole(); else showPage(flow.get(step - 1));
        Button next = findViewById(R.id.tour_next);
        next.setText(canEditProfile() ? R.string.onboarding_profile_save_finish
                : step == flow.size() ? R.string.tour_finish : R.string.tour_next);
        next.setEnabled((step > 0 || roleChosen) && !avatarPending());
        next.setOnClickListener(v -> next());
        TextView skip = findViewById(R.id.tour_skip);
        skip.setVisibility(step == 0 ? View.GONE : View.VISIBLE);
        skip.setText(replay ? R.string.tour_skip : atProfile() ? R.string.onboarding_profile_skip
                : R.string.onboarding_skip_to_profile);
        skip.setOnClickListener(v -> skip());
        InputFocusPolicy.openActivityForReading(this);
        ScrollView current = findViewById(R.id.tour_scroll);
        current.post(() -> { if (!isFinishing()) current.scrollTo(0, scroll); });
    }

    private void chooseRole() {
        body.setTag("onboarding_page:role");
        TextView title = OnboardingPageUi.text(body, getString(R.string.onboarding_choose_role), 28, false);
        title.setId(R.id.tour_step_title); title.setTypeface(null, android.graphics.Typeface.BOLD);
        androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
        LinearLayout.LayoutParams heading = (LinearLayout.LayoutParams) title.getLayoutParams();
        heading.bottomMargin = dp(20); title.setLayoutParams(heading);
        body.addView(new OnboardingRolePickerView(this, roleChosen ? selectedRole : null, this::requestRole),
                new LinearLayout.LayoutParams(-1, -2));
    }

    private void requestRole(DeviceRolePreferences.Mode role) {
        if (replay || role == DeviceRolePreferences.get(this)) { choose(role); return; }
        if (!localRoleAuthority()) { blockedRoleNotice(); return; }
        if (role == DeviceRolePreferences.Mode.DOM_ONLY && DeviceRolePreferences.hasSubProtection(this)) {
            notice(getString(R.string.device_role_end_session)); return;
        }
        Runnable apply = () -> {
            if (localRoleAuthority() && DeviceRolePreferences.set(this, role)) choose(role);
            else notice(getString(R.string.device_role_change_unavailable));
        };
        if (OnboardingState.isPristine(this)) apply.run();
        else if (!ControllerPinManager.hasCredentials(this))
            ControllerPinGate.setupLocalPin(this, () -> render(true));
        else ControllerPinGate.authenticate(this, apply, false);
    }

    private void choose(DeviceRolePreferences.Mode role) {
        selectedRole = role; roleChosen = true;
        flow = OnboardingFlow.pages(role, !replay); step = 0; render();
    }

    private boolean localRoleAuthority() {
        try { return People.keyholder().state() == KeyholderProvider.State.NONE && People.isLocalConfigurationAllowed(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void blockedRoleNotice() {
        int message = R.string.device_role_managed;
        try {
            KeyholderProvider.State state = People.keyholder().state();
            if (state == KeyholderProvider.State.UNAVAILABLE) message = R.string.device_role_unavailable;
            else if (state == KeyholderProvider.State.PENDING) message = R.string.keyholder_pairing_in_progress;
        } catch (RuntimeException unavailable) { message = R.string.device_role_unavailable; }
        notice(getString(message));
    }

    private void showPage(OnboardingPage spec) {
        OnboardingPageUi.render(body, spec);
        switch (spec.kind) {
            case SECURITY: security(); break;
            case PERMISSIONS: permissions(); break;
            case PROFILE: if (canEditProfile()) profile(); break;
            default: break;
        }
        if (spec.action != OnboardingPage.Action.NONE)
            button(body, getString(spec.actionLabel), () -> performAction(spec.action))
                    .setTag("onboarding_action:" + spec.id);
        if (spec.scene == OnboardingPage.Scene.CONNECT_DOM || spec.scene == OnboardingPage.Scene.CONNECT_SUB
                || spec.scene == OnboardingPage.Scene.SWITCH_ROLES) {
            body.addView(new com.subhub.app.relationships.RelationshipPanel(this,
                    "tour:" + selectedRole.name() + ":" + spec.id,
                    () -> step > 0 && step <= flow.size() && flow.get(step - 1) == spec,
                    () -> true), new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private void next() {
        if (step == 0 && !roleChosen) return;
        if (step != flow.size()) {
            step++; render(); return;
        }
        finishSetup(canEditProfile());
    }

    private void skip() {
        if (replay || atProfile()) {
            finishSetup(false);
        } else if (canFinishSetup()) {
            step = flow.size();
            render();
        }
    }

    private void performAction(OnboardingPage.Action action) {
        saveDraft();
        if (action == OnboardingPage.Action.HARDCORE) {
            if (!DeviceRolePreferences.supportsSub(this) || DeviceRolePreferences.isDomWorkspace(this)) {
                notice(getString(R.string.onboarding_hardcore_sub_only)); return;
            }
            startActivity(new Intent(this, GlobalSettingsActivity.class).putExtra("settings_group", "permissions"));
        } else {
            boolean dom = action == OnboardingPage.Action.PAIR_SUB;
            if (dom && !DeviceRolePreferences.supportsDom(this) || !dom && !DeviceRolePreferences.supportsSub(this)) {
                notice(getString(R.string.onboarding_replay_action)); return;
            }
            if (dom && !localRoleAuthority()) { blockedRoleNotice(); return; }
            Runnable open = () -> {
                if (dom && !localRoleAuthority()) { blockedRoleNotice(); return; }
                if (dom && !DeviceRolePreferences.supportsDom(this) || !dom && !DeviceRolePreferences.supportsSub(this)) return;
                if (People.connectionUi() != null) People.connectionUi().openPairing(this, dom);
                else notice(getString(R.string.role_pairing_unavailable));
            };
            if (dom && !ControllerPinManager.hasCredentials(this) && !ControllerPinManager.allowsUnkeyedAccess(this)) {
                for (int i = 0; i < flow.size(); i++) if (flow.get(i).kind == OnboardingPage.Kind.SECURITY) { step = i + 1; break; }
                render(); notice(getString(R.string.device_role_pin_setup_required)); return;
            }
            if (dom) ControllerPinGate.unlock(this, open, false); else open.run();
        }
    }

    private boolean domOnly() { return selectedRole == DeviceRolePreferences.Mode.DOM_ONLY; }

    private void security() {
        LinearLayout local = card(body); local.setId(R.id.keyholder_setup_local);
        if (!localRoleAuthority()) {
            text(local, getString(R.string.keyholder_remote_control), 17, false);
            text(local, getString(R.string.keyholder_remote_help), 14, true); return;
        }
        boolean pin = ControllerPinManager.isConfigured(this);
        text(local, getString(pin ? R.string.onboarding_security_ready : R.string.onboarding_security_body), 15, false);
        button(local, getString(pin ? R.string.keyholder_pin_change : R.string.controller_pin_set),
                () -> ControllerPinGate.setupLocalPin(this, () -> render(true)))
                .setId(R.id.keyholder_pin_change_button);
    }

    private void permissions() {
        FeatureModuleManager modules = new FeatureModuleManager(this);
        censor = modules.isCensorEnabled(); limits = modules.isLimitsEnabled(); wallet = modules.isWalletEnabled();
        boolean runtime = DeviceRolePreferences.supportsSub(this) && !domOnly() && (censor || limits);
        if (runtime)
            permission(
                    R.string.tour_accessibility_title,
                    R.string.tour_accessibility_help,
                    new AppModeManager(this).isAccessibilityEnabled(),
                    () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        if (DeviceRolePreferences.supportsSub(this) && !domOnly() && censor)
            permission(
                    R.string.tour_overlay_title,
                    R.string.tour_overlay_help,
                    Settings.canDrawOverlays(this),
                    () ->
                            startActivity(
                                    new Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + getPackageName()))));
        if (Build.VERSION.SDK_INT >= 33 && (domOnly() || runtime || wallet))
            permission(
                    R.string.tour_notifications_title,
                    R.string.tour_notifications_help,
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED,
                    () -> notifications.launch(Manifest.permission.POST_NOTIFICATIONS));
        if (runtime)
            button(body, getString(R.string.permission_setup_open), () -> startActivity(
                    new Intent(this, com.subhub.app.help.PermissionSetupActivity.class)));
        if (Build.VERSION.SDK_INT < 33 && domOnly() || !domOnly() && !runtime && !wallet)
            text(body, getString(R.string.tour_no_permissions), 15, true);
    }

    private void permission(int name, int reason, boolean ready, Runnable open) {
        LinearLayout c = card(body);
        text(c, getString(name), 17, false).setTypeface(null, android.graphics.Typeface.BOLD);
        text(c, getString(reason), 14, true);
        button(c, getString(ready ? R.string.tour_allowed : R.string.tour_allow), open)
                .setEnabled(!ready);
        c.getChildAt(c.getChildCount() - 1).setTag("onboarding_permission:" + getResources().getResourceEntryName(name));
    }

    private boolean atProfile() {
        return OnboardingFlow.PROFILE.equals(OnboardingFlow.pageId(flow, step));
    }

    private boolean canEditProfile() {
        return atProfile() && !replay && selectedRole == DeviceRolePreferences.get(this)
                && ProfileStore.mayEdit(this, DeviceRolePreferences.isDomWorkspace(this));
    }

    private boolean avatarPending() {
        return canEditProfile() && AsyncUiScope.forPage(this).isPending(AVATAR_IMPORT);
    }

    private void profile() {
        profileDom = DeviceRolePreferences.isDomWorkspace(this);
        profileRole = selectedRole;
        ProfileData saved = ProfileStore.load(this, profileDom);
        Bundle draft = profileDraft != null && profileDraft.getBoolean("dom") == profileDom
                && profileRole.name().equals(profileDraft.getString("role"))
                ? profileDraft : Bundle.EMPTY;
        profileAvatar = draft.getString("avatar", saved.avatar);
        LinearLayout form = card(body);
        form.setTag("setup_profile_form");
        LinearLayout portraitRow = new LinearLayout(this);
        portraitRow.setGravity(Gravity.CENTER_VERTICAL);
        form.addView(portraitRow, new LinearLayout.LayoutParams(-1, -2));
        profilePortrait = new LinearLayout(this);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(dp(56), -2);
        previewParams.setMarginEnd(dp(16));
        portraitRow.addView(profilePortrait, previewParams);
        renderProfileAvatar();
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        portraitRow.addView(actions, new LinearLayout.LayoutParams(0, -2, 1));
        button(actions, getString(R.string.onboarding_profile_choose_avatar), () -> {
            if (!canEditProfile() || avatarPending()) return;
            avatarPickerDom = profileDom;
            avatarPickerRole = profileRole.name();
            avatarPicker.launch("image/*");
        }).setTag("setup_profile_choose_avatar");
        profileName = profileInput(form, R.string.profile_names_title,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                ProfileNames.MAX_LENGTH, draft.getString("name", ProfileNames.chosen(this, profileDom)), "name");
        FormRow details = new FormRow(this, null);
        form.addView(details, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout gender = profileColumn(details), age = profileColumn(details);
        profileGender = profileInput(gender, R.string.onboarding_profile_gender,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                ProfileData.MAX_GENDER_LENGTH, draft.getString("gender", saved.gender), "gender");
        profileAge = profileInput(age, R.string.onboarding_profile_age, android.text.InputType.TYPE_CLASS_NUMBER, 3,
                draft.getString("age", saved.age == 0 ? "" : Integer.toString(saved.age)), "age");
        profileAbout = profileInput(form, R.string.profile_about_optional,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                ProfileData.MAX_ABOUT_LENGTH, draft.getString("about", saved.about), "about");
        profileAbout.setSingleLine(false);
        profileAbout.setMinLines(3);
        profileAbout.setGravity(Gravity.TOP | Gravity.START);
    }

    private LinearLayout profileColumn(FormRow row) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        row.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
        return column;
    }

    private EditText profileInput(LinearLayout parent, int label, int type, int max, String value, String field) {
        TextView heading = fieldLabel(parent, getString(label));
        EditText edit = input(parent, label, type);
        edit.setHint((CharSequence) null);
        edit.setId(View.generateViewId());
        heading.setLabelFor(edit.getId());
        edit.setTag("setup_profile_" + field);
        edit.setSaveEnabled(false);
        InputBounds.limit(edit, max);
        edit.setText(value);
        return edit;
    }

    private void rememberProfile() {
        if (profileName == null) return;
        Bundle draft = new Bundle();
        draft.putBoolean("dom", profileDom);
        draft.putString("role", profileRole.name());
        draft.putString("name", profileName.getText().toString());
        draft.putString("gender", profileGender.getText().toString());
        draft.putString("age", profileAge.getText().toString());
        draft.putString("about", profileAbout.getText().toString());
        draft.putString("avatar", profileAvatar);
        profileDraft = draft;
    }

    private void renderProfileAvatar() {
        profilePortrait.removeAllViews();
        ProfileAvatarView preview = new ProfileAvatarView(this,
                new ProfileData(ProfileStore.load(this, profileDom).name, "", profileAvatar));
        profilePortrait.addView(preview, new LinearLayout.LayoutParams(dp(56), dp(56)));
    }

    private void importProfileAvatar(Uri uri) {
        if (uri == null || !canEditProfile() || profileDom != avatarPickerDom
                || !selectedRole.name().equals(avatarPickerRole)) return;
        Context app = getApplicationContext();
        boolean expectedDom = avatarPickerDom;
        DeviceRolePreferences.Mode expectedRole = profileRole;
        AsyncUiScope.forPage(this).load(AVATAR_IMPORT, () -> ProfileImages.importImage(app, uri),
                avatar -> {
                    if (!canEditProfile() || profileDom != expectedDom || profileRole != expectedRole) return;
                    profileAvatar = avatar;
                    renderProfileAvatar();
                    findViewById(R.id.tour_next).setEnabled(true);
                }, failure -> {
                    if (!canEditProfile() || profileDom != expectedDom || profileRole != expectedRole) return;
                    findViewById(R.id.tour_next).setEnabled(true);
                    notice(getString(R.string.profile_image_failed));
                });
        findViewById(R.id.tour_next).setEnabled(false);
    }

    private boolean saveProfile() {
        if (profileName == null || profileRole != selectedRole
                || profileDom != DeviceRolePreferences.isDomWorkspace(this)) return false;
        int age;
        try { age = ProfileData.parseAge(profileAge.getText().toString()); }
        catch (IllegalArgumentException invalid) {
            profileAge.setError(getString(R.string.profile_age_invalid));
            return false;
        }
        try {
            if (ProfileStore.save(this, profileDom, profileName.getText().toString(),
                    profileAbout.getText().toString(), profileAvatar, profileGender.getText().toString(), age)) {
                com.subhub.app.remote.RemoteFeature.get(this).changed();
                return true;
            }
        } catch (IllegalArgumentException invalid) {
            // ProfileStore also validates the persisted image data.
        }
        notice(getString(R.string.profile_save_failed));
        return false;
    }

    private void saveDraft() {
        if (!replay && OnboardingState.inProgress(this)) getSharedPreferences("subhub_onboarding", 0).edit()
                .putInt("draft_step", step).putInt("draft_flow_version", OnboardingFlow.VERSION)
                .putString("draft_page", OnboardingFlow.pageId(flow, step))
                .putString("draft_role", selectedRole.name()).putBoolean("draft_role_chosen", roleChosen)
                .remove("draft_wallet_rules").remove("draft_style")
                .remove("draft_appearance_changed").remove("draft_appearance_authorized")
                .remove("draft_censor").remove("draft_limits").remove("draft_wallet").apply();
    }

    private boolean canFinishSetup() {
        if (!replay && DeviceRolePreferences.get(this) == DeviceRolePreferences.Mode.DOM_ONLY
                && !ControllerPinManager.isConfigured(this)) {
            for (int i = 0; i < flow.size(); i++) if (flow.get(i).kind == OnboardingPage.Kind.SECURITY) { step = i + 1; break; }
            render(); notice(getString(R.string.device_role_pin_setup_required)); return false;
        }
        return true;
    }

    private void finishSetup(boolean persistProfile) {
        if (!canFinishSetup()) return;
        if (persistProfile && (avatarPending() || !saveProfile())) return;
        if (!replay) {
            if (!ControllerPinManager.hasCredentials(this)) ControllerPinManager.useWithoutKeyholder(this);
            OnboardingState.complete(this); ControllerPinManager.enterSubMode();
        }
        startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }
}
