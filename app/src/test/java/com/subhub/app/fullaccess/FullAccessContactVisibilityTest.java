package com.subhub.app.fullaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class FullAccessContactVisibilityTest {
    @Test public void hidesOnlyRowsWithoutDisplayableContactContent() throws Exception {
        assertFalse(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("id", "blank")));
        assertFalse(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("title", "  ").put("detail", "\n")));
        assertTrue(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("title", "Name only")));
        assertTrue(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("detail", "123456")));
        assertTrue(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("detail", "a@example.invalid")));
        assertTrue(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("hasPhoto", true)));
        assertTrue(FullAccessViewer.hasVisibleContactContent(new JSONObject().put("photo", "photo")));
    }
}
