package com.subhub.app.onboarding;

import com.subhub.app.R;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import static com.subhub.app.onboarding.OnboardingPage.Scene;
import static com.subhub.app.onboarding.OnboardingPage.Workspace;

/** Sub setup followed by Dom lessons; page workspaces describe the lesson's context. */
public final class BothOnboardingFlow {
    private BothOnboardingFlow() {}

    public static List<OnboardingPage> pages() {
        List<OnboardingPage> pages = new ArrayList<>();
        EnumSet<Scene> sharedStories = EnumSet.noneOf(Scene.class);
        pages.add(OnboardingPage.setup(OnboardingFlow.BOTH_SWITCH_PIN,
                R.string.controller_pin_setup_title, R.string.controller_pin_setup_body,
                Scene.SECURITY, Workspace.DEVICE, OnboardingPage.Kind.SECURITY));
        append(pages, SubOnboardingFlow.pages(), sharedStories);

        pages.add(OnboardingPage.story(
                "both_dom_handoff",
                R.string.onboarding_both_handoff_title,
                R.string.onboarding_both_handoff_description,
                Scene.SWITCH_ROLES,
                Workspace.DOM,
                OnboardingPage.detail(R.string.onboarding_both_target_title,
                        R.string.onboarding_both_target_body),
                OnboardingPage.detail(R.string.onboarding_both_switch_title,
                        R.string.onboarding_both_switch_body),
                OnboardingPage.detail(R.string.onboarding_both_access_title,
                        R.string.onboarding_both_access_body)));

        append(pages, DomOnboardingFlow.pages(), sharedStories);
        return Collections.unmodifiableList(pages);
    }

    private static void append(List<OnboardingPage> target, List<OnboardingPage> source,
            EnumSet<Scene> sharedStories) {
        for (OnboardingPage page : source) {
            // Pairing is taught once in Sub; the Dom handoff reuses that relationship.
            // Device-wide permissions follow the complete journey in the activity.
            if (page.scene == Scene.CONNECT_SUB || page.scene == Scene.PERMISSIONS
                    || page.scene == Scene.SWITCH_ROLES) continue;

            // Both uses the Sub's feature consent lesson where the two roles cover it.
            if ((page.scene == Scene.LOCAL_FEATURES || page.scene == Scene.HARDCORE)
                    && !sharedStories.add(page.scene)) continue;

            target.add(page);
        }
    }
}
