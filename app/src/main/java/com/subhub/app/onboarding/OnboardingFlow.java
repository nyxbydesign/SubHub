package com.subhub.app.onboarding;

import com.subhub.app.R;
import com.subhub.app.security.DeviceRolePreferences;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Stable page identities keep a resumed draft independent of presentation order. */
public final class OnboardingFlow {
    public static final int VERSION = 6;
    public static final int STABLE_IDS_VERSION = 3;
    public static final String ROLE = "role";
    public static final String BOTH_SWITCH_PIN = "both_switch_pin";
    public static final String PROFILE = "setup_profile";
    private static final String SUB_FEATURES = "sub_allowed_features";
    private OnboardingFlow() { }

    public static List<OnboardingPage> pages(DeviceRolePreferences.Mode role) {
        return pages(role, true);
    }

    static List<OnboardingPage> pages(DeviceRolePreferences.Mode role, boolean includeProfile) {
        List<OnboardingPage> pages = new ArrayList<>(role == DeviceRolePreferences.Mode.SUB_ONLY
                ? SubOnboardingFlow.pages() : role == DeviceRolePreferences.Mode.DOM_ONLY
                ? DomOnboardingFlow.pages() : BothOnboardingFlow.pages());
        pages.add(OnboardingPage.setup("device_permissions", R.string.tour_permissions,
                R.string.onboarding_permissions_body, OnboardingPage.Scene.PERMISSIONS,
                OnboardingPage.Workspace.DEVICE, OnboardingPage.Kind.PERMISSIONS));
        if (includeProfile) pages.add(OnboardingPage.setup(PROFILE, R.string.onboarding_profile_title,
                R.string.onboarding_profile_body, OnboardingPage.Scene.PROFILE,
                OnboardingPage.Workspace.DEVICE, OnboardingPage.Kind.PROFILE));
        Set<String> ids = new HashSet<>();
        for (OnboardingPage page : pages)
            if (!ids.add(page.id)) throw new IllegalStateException("Duplicate setup page identity");
        return Collections.unmodifiableList(pages);
    }

    public static int index(List<OnboardingPage> pages, String id) {
        for (int i = 0; i < pages.size(); i++) if (pages.get(i).id.equals(id)) return i + 1;
        return 0;
    }

    public static String pageId(List<OnboardingPage> pages, int step) {
        return step > 0 && step <= pages.size() ? pages.get(step - 1).id : ROLE;
    }

    public static String resumePage(List<OnboardingPage> pages, String id) {
        if (index(pages, id) > 0 || ROLE.equals(id)) return id;
        if (!pages.isEmpty() && ("dom_security".equals(id) || "sub_security".equals(id)))
            return index(pages, BOTH_SWITCH_PIN) > 0 ? BOTH_SWITCH_PIN : pages.get(0).id;
        // Finish the Sub lessons before reaching the moved Dom settings later in Both.
        if ("sub_appearance".equals(id) || "sub_wallet".equals(id) || "sub_apps".equals(id))
            return index(pages, SUB_FEATURES) > 0 ? SUB_FEATURES : ROLE;
        if ("dom_hardcore".equals(id))
            return index(pages, "dom_create_task") > 0 ? "dom_create_task" : ROLE;
        if ("dom_add_sub".equals(id))
            return index(pages, "dom_wallet") > 0 ? "dom_wallet" : ROLE;
        return ROLE;
    }

    public static String legacyPage(List<OnboardingPage> pages, int version, int step) {
        if (version < 2 || step <= 0 || pages.isEmpty()) return ROLE;
        // Numeric steps 1–3 were the retired appearance, Wallet, and app editors.
        if (step <= 3) return index(pages, SUB_FEATURES) > 0 ? SUB_FEATURES : pages.get(0).id;
        OnboardingPage.Kind kind = step == 4 ? OnboardingPage.Kind.SECURITY : OnboardingPage.Kind.PERMISSIONS;
        for (OnboardingPage page : pages) if (page.kind == kind) return page.id;
        return pages.get(0).id;
    }
}
