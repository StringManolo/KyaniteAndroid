package com.termux.x11;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Simplified version of Termux:X11's preference store: same API used by LorieView / TouchInputHandler /
 * InputEventSender, backed by one SharedPreferences file. (No Activity, no preference screens.)
 */
public class PrefsProto {
    public static class Preference {
        protected final String key;
        protected final Class<?> type;
        protected final Object defValue;

        protected Preference(String key, Class<?> class_, Object default_) {
            this.key = key;
            this.type = class_;
            this.defValue = default_;
        }

        public ListPreference asList() { return (ListPreference) this; }
        public StringPreference asString() { return (StringPreference) this; }
        public IntPreference asInt() { return (IntPreference) this; }
        public BooleanPreference asBoolean() { return (BooleanPreference) this; }
    }

    public class BooleanPreference extends Preference {
        public BooleanPreference(String key, boolean defValue) { super(key, boolean.class, defValue); }
        public boolean get() { return preferences.getBoolean(key, (boolean) defValue); }
        public void put(boolean v) { preferences.edit().putBoolean(key, v).apply(); }
    }

    public class IntPreference extends Preference {
        public IntPreference(String key, int defValue) { super(key, int.class, defValue); }
        public int get() { return preferences.getInt(key, (int) defValue); }
        public int defValue() { return (int) defValue; }
    }

    public class StringPreference extends Preference {
        public StringPreference(String key, String defValue) { super(key, String.class, defValue); }
        public String get() { return preferences.getString(key, (String) defValue); }
        public void put(String v) { preferences.edit().putString(key, v).apply(); }
    }

    public class ListPreference extends Preference {
        public ListPreference(String key, String defValue) { super(key, String[].class, defValue); }
        public String get() { return preferences.getString(key, (String) defValue); }
        public void put(String v) { preferences.edit().putString(key, v).apply(); }
    }

    protected Context ctx;
    protected SharedPreferences preferences;

    protected PrefsProto() {}

    public void attach(Context ctx, SharedPreferences preferences) {
        this.ctx = ctx;
        this.preferences = preferences;
    }

    public SharedPreferences get() { return preferences; }
}
