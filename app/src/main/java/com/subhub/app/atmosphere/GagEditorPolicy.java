package com.subhub.app.atmosphere;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

final class GagEditorPolicy {
    private GagEditorPolicy() {}

    static boolean allowsReplacement(EditorInfo editor, String ownPackage) {
        return editor != null && allowsReplacement(editor.packageName, ownPackage, editor.inputType, editor.imeOptions);
    }

    static boolean allowsKeyPreview(EditorInfo editor) {
        if (editor == null || (editor.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return false;
        int inputType = editor.inputType;
        boolean numericPassword = (inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER
                && (inputType & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        return inputType != InputType.TYPE_NULL && !isTextPassword(inputType) && !numericPassword;
    }

    static boolean isTextPassword(int inputType) {
        if ((inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
    }

    static boolean allowsReplacement(String editorPackage, String ownPackage, int inputType, int imeOptions) {
        if (editorPackage == null || ownPackage.equals(editorPackage)) return false;
        if ((inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT
                || (imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
                || (inputType & (InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        | InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE)) != 0) return false;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return variation == InputType.TYPE_TEXT_VARIATION_NORMAL
                || variation == InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE
                || variation == InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
    }
}
