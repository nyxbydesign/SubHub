package com.subhub.app.atmosphere;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.R;

final class KeyboardPreferences {
    static final String NAME = "local_keyboard_preferences";
    private final SharedPreferences store;
    private final Context context;

    KeyboardPreferences(Context context) {
        this.context = context;
        store = context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    int get(KeyboardOptions.Number option) { return option.clamp(store.getInt(key(option), option.initial)); }
    boolean get(KeyboardOptions.Toggle option) { return store.getBoolean(key(option), option.initial); }
    int get(KeyboardOptions.Shade option) {
        // Only a missing preference follows the accent. An explicitly chosen color stays as saved.
        int fallback = option == KeyboardOptions.Shade.ACTION ? context.getColor(R.color.keyboard_accent) : option.initial;
        return store.getInt(key(option), fallback);
    }
    void set(KeyboardOptions.Number option, int value) { store.edit().putInt(key(option), option.clamp(value)).apply(); }
    void set(KeyboardOptions.Toggle option, boolean value) { store.edit().putBoolean(key(option), value).apply(); }
    void set(KeyboardOptions.Shade option, int value) { store.edit().putInt(key(option), value).apply(); }
    void listen(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        store.registerOnSharedPreferenceChangeListener(listener);
    }
    void unlisten(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        store.unregisterOnSharedPreferenceChangeListener(listener);
    }
    void reset() { store.edit().clear().apply(); }

    private static String key(Enum<?> option) { return option.name(); }
}
