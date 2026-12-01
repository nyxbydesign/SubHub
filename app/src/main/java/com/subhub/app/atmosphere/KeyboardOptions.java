package com.subhub.app.atmosphere;

/** The local keyboard's supported settings and bounds. No contract or editor data belongs here. */
final class KeyboardOptions {
    private KeyboardOptions() {}

    static final int BILINGUAL = 0, ENGLISH = 1, GERMAN = 2;
    static final int ARTWORK = 0, SOLID = 1, GRADIENT = 2;

    enum Number {
        LANGUAGE(BILINGUAL, BILINGUAL, GERMAN), BACKGROUND(ARTWORK, ARTWORK, GRADIENT),
        WIDTH(100, 75, 100), PORTRAIT_HEIGHT(64, 46, 80), LANDSCAPE_HEIGHT(39, 32, 50),
        LABEL_SIZE(100, 70, 120), HORIZONTAL_GAP(3, 0, 5), PORTRAIT_GAP(6, 0, 10),
        LANDSCAPE_GAP(2, 0, 5), KEY_RADIUS(7, 0, 18), ACTION_RADIUS(28, 0, 32),
        PORTRAIT_PADDING(17, 0, 30), LANDSCAPE_PADDING(5, 0, 18),
        ARTWORK_OPACITY(41, 0, 100), ARTWORK_SCALE(100, 50, 180), ARTWORK_OFFSET(4, 0, 100);

        final int initial, min, max;
        Number(int initial, int min, int max) {
            this.initial = initial;
            this.min = min;
            this.max = max;
        }
        int clamp(int value) { return Math.max(min, Math.min(max, value)); }
    }

    enum Toggle {
        SUGGESTIONS(true), CLIPBOARD(true), CLIPBOARD_SHORTCUT(true),
        NUMBER_ROW(false), SYMBOL_HINTS(true), KEY_PREVIEW(true), HAPTICS(true);
        final boolean initial;
        Toggle(boolean initial) { this.initial = initial; }
    }

    enum Shade {
        BACKGROUND_TOP(0xff000000, false), BACKGROUND_BOTTOM(0xff262037, false),
        LETTER(0x907d7d7d, true), MODIFIER(0x88181818, true), ACTION(0xff5e97f6, true),
        LABEL(0xfff6f6f6, false), HINT(0xffdadada, false);
        final int initial;
        final boolean transparency;
        Shade(int initial, boolean transparency) { this.initial = initial; this.transparency = transparency; }
    }

    static String[] letterRows(int language) {
        return language == GERMAN ? new String[]{"qwertzuiopü", "asdfghjklöä", "yxcvbnm"}
                : new String[]{"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    }

    static String languageTag(int language, String systemLanguage) {
        if (language == ENGLISH) return "en";
        if (language == GERMAN) return "de";
        return "de".equals(systemLanguage) ? "de" : "en";
    }

    static String dictionaryAsset(int language) {
        return "gag_words/" + switch (language) {
            case ENGLISH -> "words-en.tsv";
            case GERMAN -> "words-de.tsv";
            default -> "words.tsv";
        };
    }

    static int scaleLabel(int base, int percent) { return Math.round(base * percent / 100f); }

    static int parseColor(String text, boolean transparency) {
        String hex = text.trim();
        if (hex.startsWith("#")) hex = hex.substring(1);
        if (!hex.matches(transparency ? "[0-9a-fA-F]{6}([0-9a-fA-F]{2})?" : "[0-9a-fA-F]{6}"))
            throw new IllegalArgumentException("Expected hex color");
        long value = Long.parseLong(hex, 16);
        return (int) (hex.length() == 6 ? value | 0xff000000L : value);
    }
}
