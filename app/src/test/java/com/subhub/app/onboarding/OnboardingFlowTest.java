package com.subhub.app.onboarding;

import static org.junit.Assert.*;
import com.subhub.app.security.DeviceRolePreferences.Mode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public final class OnboardingFlowTest {
    @Test public void eachRoleEndsWithDevicePermissionsThenOneOptionalProfileAndStableUniqueIds() {
        for (Mode mode : Mode.values()) {
            List<OnboardingPage> pages = OnboardingFlow.pages(mode);
            Set<String> ids = new HashSet<>();
            int permissions = 0;
            for (OnboardingPage page : pages) {
                assertTrue(ids.add(page.id));
                if (page.kind == OnboardingPage.Kind.PERMISSIONS) permissions++;
            }
            assertFalse(ids.contains("sub_apps"));
            assertEquals(1, permissions);
            assertEquals(OnboardingPage.Kind.PERMISSIONS, pages.get(pages.size() - 2).kind);
            assertEquals(OnboardingPage.Kind.PROFILE, pages.get(pages.size() - 1).kind);
            assertEquals(OnboardingFlow.PROFILE, pages.get(pages.size() - 1).id);
            assertEquals(OnboardingPage.Workspace.DEVICE, pages.get(pages.size() - 1).workspace);
            assertEquals(pages.subList(0, pages.size() - 1).stream().map(page -> page.id)
                    .collect(java.util.stream.Collectors.toList()),
                    OnboardingFlow.pages(mode, false).stream().map(page -> page.id)
                            .collect(java.util.stream.Collectors.toList()));
            assertThrows(UnsupportedOperationException.class, pages::clear);
            for (int step = 1; step <= pages.size(); step++)
                assertEquals(step, OnboardingFlow.index(pages, OnboardingFlow.pageId(pages, step)));
        }
    }

    @Test public void olderLocalDraftsResumeAtFeatureConsentWithoutGrantingDomCapabilities() {
        List<OnboardingPage> sub = OnboardingFlow.pages(Mode.SUB_ONLY);
        for (Mode mode : List.of(Mode.SUB_ONLY, Mode.BOTH))
            for (int step = 1; step <= 3; step++)
                assertEquals("sub_allowed_features", OnboardingFlow.legacyPage(OnboardingFlow.pages(mode), 2, step));
        assertEquals("sub_connect_dom", OnboardingFlow.legacyPage(sub, 2, 4));
        assertKind(sub, 2, 5, OnboardingPage.Kind.PERMISSIONS);
        for (int step = 0; step <= 5; step++) {
            assertEquals(OnboardingFlow.ROLE, OnboardingFlow.legacyPage(sub, 1, step));
        }
        assertEquals(OnboardingFlow.ROLE, OnboardingFlow.legacyPage(sub, 2, 0));
    }

    @Test public void olderDomLocalEditorDraftsResolveToPairingAndNeverAddSubEditors() {
        List<OnboardingPage> dom = OnboardingFlow.pages(Mode.DOM_ONLY);
        for (int old = 1; old <= 4; old++) {
            OnboardingPage page = dom.get(OnboardingFlow.index(dom, OnboardingFlow.legacyPage(dom, 2, old)) - 1);
            assertEquals("dom_add_sub", page.id);
        }
        assertEquals(0, OnboardingFlow.index(dom, "sub_apps"));
        assertEquals(OnboardingFlow.ROLE, OnboardingFlow.pageId(dom, -1));
    }

    @Test public void removedStablePagesResumeInTheirOwnRoleWithoutRepeatingPairing() {
        for (Mode mode : Mode.values()) {
            List<OnboardingPage> pages = OnboardingFlow.pages(mode);
            for (OnboardingPage page : pages)
                assertEquals(page.id, OnboardingFlow.resumePage(pages, page.id));
            assertEquals(OnboardingFlow.ROLE, OnboardingFlow.resumePage(pages, "unknown_future_page"));
            assertEquals(OnboardingFlow.ROLE, OnboardingFlow.resumePage(pages, null));
        }
        List<OnboardingPage> sub = OnboardingFlow.pages(Mode.SUB_ONLY);
        List<OnboardingPage> dom = OnboardingFlow.pages(Mode.DOM_ONLY);
        List<OnboardingPage> both = OnboardingFlow.pages(Mode.BOTH);
        for (List<OnboardingPage> pages : List.of(sub, both)) {
            for (String id : List.of("sub_appearance", "sub_wallet", "sub_apps"))
                assertEquals("sub_allowed_features", OnboardingFlow.resumePage(pages, id));
            int feature = OnboardingFlow.index(pages, "sub_allowed_features");
            assertEquals("sub_tasks", OnboardingFlow.pageId(pages, feature - 1));
            assertEquals("sub_hardcore", OnboardingFlow.pageId(pages, feature + 1));
        }
        assertEquals(OnboardingFlow.ROLE, OnboardingFlow.resumePage(dom, "sub_apps"));
        assertEquals("dom_create_task", OnboardingFlow.resumePage(dom, "dom_hardcore"));
        assertEquals("dom_create_task", OnboardingFlow.resumePage(both, "dom_hardcore"));
        assertEquals("dom_wallet", OnboardingFlow.resumePage(both, "dom_add_sub"));
        assertEquals("dom_add_sub", OnboardingFlow.resumePage(dom, "dom_add_sub"));
        assertEquals(OnboardingFlow.ROLE, OnboardingFlow.resumePage(sub, "dom_add_sub"));
        for (String retired : List.of("dom_security", "sub_security")) {
            assertEquals("dom_add_sub", OnboardingFlow.resumePage(dom, retired));
            assertEquals("sub_connect_dom", OnboardingFlow.resumePage(sub, retired));
            assertEquals(OnboardingFlow.BOTH_SWITCH_PIN, OnboardingFlow.resumePage(both, retired));
        }
        assertEquals(6, sub.size()); assertEquals(9, dom.size()); assertEquals(13, both.size());
    }

    private void assertKind(List<OnboardingPage> pages, int version, int old, OnboardingPage.Kind expected) {
        String id = OnboardingFlow.legacyPage(pages, version, old);
        assertEquals(expected, pages.get(OnboardingFlow.index(pages, id) - 1).kind);
    }
}
