package com.subhub.app.atmosphere;

import static org.junit.Assert.*;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class GagRulesTest {
    @Test public void everyWordUsesAConfiguredReplacementAndPreservesTrailingQuotes() {
        GagRules rules = new GagRules(GagRules.Mode.ALL, 1, Set.of(), List.of("mmph", "mph"));
        assertEquals("mph", rules.complete("hello", size -> size - 1));
        assertEquals("mmph’", rules.complete("world’", size -> 0));
        assertEquals("'", rules.complete("'", size -> 0));
    }

    @Test public void intervalCountsOnlyCompletedWords() {
        GagRules rules = new GagRules(GagRules.Mode.INTERVAL, 2, Set.of(), List.of("mph"));
        assertEquals("one", rules.complete("one", size -> 0));
        assertEquals("", rules.complete("", size -> 0));
        assertEquals("mph", rules.complete("two", size -> 0));
        assertEquals("three", rules.complete("three", size -> 0));
    }

    @Test public void specificWordsMatchCaseInsensitivelyWithoutSubstringMatches() {
        GagRules rules = new GagRules(GagRules.Mode.MATCH, 1, Set.of("hello", "don't"), List.of("mph"));
        assertEquals("mph", rules.complete("HELLO", size -> 0));
        assertEquals("hellos", rules.complete("hellos", size -> 0));
        assertEquals("mph", rules.complete("Don't", size -> 0));
    }

    @Test public void authoredPairsStayDeterministicAndCoexistWithLegacyMatches() throws Exception {
        GagSettings settings = new GagSettings(true, GagRules.Mode.MATCH, 1, "hello", "mph\nmmph",
                Map.of("Welcome", new GagWordPairs.Rule(List.of("good evening"), false),
                        "Don't", new GagWordPairs.Rule(List.of("hush"), false)));
        GagSettings restored = GagSettings.from(settings.json());
        assertEquals(settings, restored);
        assertEquals("hush", settings.json().getJSONObject("pairs").get("Don't"));
        GagRules rules = restored.rules();
        assertEquals("good evening’", rules.complete("WELCOME’", size -> { throw new AssertionError(); }));
        assertEquals("hush", rules.complete("Don't", size -> { throw new AssertionError(); }));
        assertEquals("mph", rules.complete("HELLO", size -> 0));
        assertEquals("mmph", rules.complete("HELLO", size -> 1));
        assertEquals("accepted", rules.complete("welcomes", "accepted", size -> { throw new AssertionError(); }));
    }

    @Test public void eachMatchChoosesAgainAndExactCaseTakesPrecedenceOverTheFallback() throws Exception {
        var pairs = Map.of("god", new GagWordPairs.Rule(GagSettings.items(" Goddess \r\n\r\n Demoness \n"), false),
                "God", new GagWordPairs.Rule(List.of("Deity"), true),
                "ONLY", new GagWordPairs.Rule(List.of("Exact"), true));
        var settings = new GagSettings(true, GagRules.Mode.MATCH, 3, "", "", pairs);
        var restored = GagSettings.from(settings.json());
        assertEquals(settings, restored);
        GagRules rules = restored.rules();
        assertEquals("Goddess", rules.complete("god", size -> { assertEquals(2, size); return 0; }));
        assertEquals("Demoness", rules.complete("god", size -> { assertEquals(2, size); return 1; }));
        assertEquals("Deity’", rules.complete("God’", size -> { throw new AssertionError(); }));
        assertEquals("Demoness", rules.complete("GOD", size -> 1));
        assertEquals("only", rules.complete("only", size -> { throw new AssertionError(); }));
        assertEquals("Exact", rules.complete("ONLY", size -> { throw new AssertionError(); }));
    }

    @Test public void otherModesUseTheSharedPoolEvenWhenPairsAreRetained() {
        var pairs = Map.of("one", new GagWordPairs.Rule(List.of("pair", "another"), false),
                "two", new GagWordPairs.Rule(List.of("pair"), true));
        assertEquals("shared", new GagRules(GagRules.Mode.ALL, 1, Set.of(), List.of("shared"), pairs)
                .complete("one", size -> 0));
        GagRules interval = new GagRules(GagRules.Mode.INTERVAL, 2, Set.of(), List.of("shared"), pairs);
        assertEquals("one", interval.complete("one", size -> 0));
        assertEquals("shared", interval.complete("two", size -> 0));
    }

    @Test public void fieldPolicyRejectsSensitiveEditors() {
        String ownPackage = "com.subhub.app";
        int text = InputType.TYPE_CLASS_TEXT;
        assertFalse(GagEditorPolicy.allowsReplacement(null, ownPackage));
        assertFalse(GagEditorPolicy.allowsReplacement(ownPackage, ownPackage, text, 0));
        assertFalse(GagEditorPolicy.allowsReplacement("other", ownPackage, text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING));
        int[] excluded = {InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
                text | InputType.TYPE_TEXT_VARIATION_PASSWORD, text | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                text | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, text | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                text | InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                text | InputType.TYPE_TEXT_VARIATION_URI, text | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS};
        for (int type : excluded) assertFalse(GagEditorPolicy.allowsReplacement("other", ownPackage, type, 0));
        assertTrue(GagEditorPolicy.allowsReplacement("other", ownPackage, text | InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE, 0));
        assertTrue(GagEditorPolicy.allowsReplacement("other", ownPackage, text | InputType.TYPE_TEXT_FLAG_MULTI_LINE, 0));
    }

    @Test public void ordinaryWebTextHonorsEditorOptOutAndPrivacy() {
        String ownPackage = "com.subhub.app";
        int webText = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
        assertTrue(GagEditorPolicy.allowsReplacement("other", ownPackage, webText, 0));
        assertTrue(GagEditorPolicy.allowsReplacement("other", ownPackage,
                webText | InputType.TYPE_TEXT_FLAG_MULTI_LINE, 0));
        assertFalse(GagEditorPolicy.allowsReplacement(ownPackage, ownPackage, webText, 0));
        assertFalse(GagEditorPolicy.allowsReplacement("other", ownPackage, webText,
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING));
        assertFalse(GagEditorPolicy.allowsReplacement("other", ownPackage,
                webText | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 0));
        assertFalse(GagEditorPolicy.allowsReplacement("other", ownPackage,
                webText | InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE, 0));
    }
}
