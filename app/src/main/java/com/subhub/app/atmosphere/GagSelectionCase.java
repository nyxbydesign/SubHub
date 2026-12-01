package com.subhub.app.atmosphere;

import android.os.Build;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

import java.util.Locale;

final class GagSelectionCase {
    private static final int MAX_SELECTION = 16_384;
    record Selection(int start, int end, String text) { }

    private GagSelectionCase() { }

    static String change(String text, Locale locale, boolean capsLock) {
        if (capsLock) return text.toUpperCase(locale);
        for (int offset = 0; offset < text.length();) {
            int point = text.codePointAt(offset);
            int next = offset + Character.charCount(point);
            if (Character.isLetter(point)) {
                return text.substring(0, offset) + text.substring(offset, next).toUpperCase(locale)
                        + text.substring(next);
            }
            offset = next;
        }
        return text;
    }

    /** Read a verified selection only; editor-relative offsets must map to the real document. */
    static Selection selection(InputConnection input) {
        if (input == null) return null;
        if (Build.VERSION.SDK_INT >= 31) {
            var surrounding = input.getSurroundingText(0, 0, 0);
            if (surrounding != null && surrounding.getOffset() >= 0)
                return slice(surrounding.getText(), surrounding.getOffset(),
                        surrounding.getSelectionStart(), surrounding.getSelectionEnd());
        }
        var request = new ExtractedTextRequest();
        request.hintMaxChars = MAX_SELECTION;
        request.hintMaxLines = 0;
        var extracted = input.getExtractedText(request, 0);
        return extracted == null || extracted.partialStartOffset >= 0 ? null
                : slice(extracted.text, extracted.startOffset, extracted.selectionStart, extracted.selectionEnd);
    }

    static Selection slice(CharSequence text, int offset, int first, int last) {
        int start = Math.min(first, last), end = Math.max(first, last);
        if (text == null || offset < 0 || start < 0 || end <= start || end > text.length()
                || end - start > MAX_SELECTION || offset > Integer.MAX_VALUE - end) return null;
        return new Selection(offset + start, offset + end, text.subSequence(start, end).toString());
    }
}
