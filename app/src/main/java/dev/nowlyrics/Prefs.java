package dev.nowlyrics;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String FILE = "nowlyrics_prefs";
    static final String KEY_STATUS_BAR_ENABLED = "status_bar_enabled";
    static final String KEY_LYRIC_SOURCE = "lyric_source";

    private Prefs() {}

    static SharedPreferences get(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static boolean isStatusBarActive(Context context) {
        return get(context).getBoolean(KEY_STATUS_BAR_ENABLED, true);
    }

    static void setStatusBarActive(Context context, boolean enabled) {
        get(context).edit().putBoolean(KEY_STATUS_BAR_ENABLED, enabled).apply();
        StatusLyricProvider.notifyChanged(context);
    }

    static LyricsData.Source lyricSource(Context context) {
        return LyricsData.Source.fromId(
                get(context).getString(KEY_LYRIC_SOURCE, LyricsData.Source.AUTO.id()));
    }

    static void setLyricSource(Context context, LyricsData.Source source) {
        get(context).edit().putString(KEY_LYRIC_SOURCE, source.id()).apply();
    }
}
