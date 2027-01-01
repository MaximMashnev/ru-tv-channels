package com.faizi.tvchannels;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

@OptIn(markerClass = UnstableApi.class)
public final class Quality {

    // 0 = Low, 1 = Auto (adaptive ABR, default), 2 = High
    public static final String[] NAMES = {"Низкое (экономия)", "Авто", "Высокое (HD)"};
    private static final String PREF_KEY = "quality_v2";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("prefs", Context.MODE_PRIVATE);
    }

    public static int get(Context c) {
        int q = prefs(c).getInt(PREF_KEY, 1);   // default Auto (pure adaptive HLS ABR)
        return (q < 0 || q >= NAMES.length) ? 1 : q;
    }

    public static void set(Context c, int q) {
        prefs(c).edit().putInt(PREF_KEY, q).apply();
    }

    public static int cycle(Context c) {
        int q = (get(c) + 1) % NAMES.length;
        set(c, q);
        return q;
    }

    /** Applies the quality level to a live track selector (re-selects without restarting). */
    public static void apply(DefaultTrackSelector ts, int q) {
        DefaultTrackSelector.Parameters.Builder b = ts.buildUponParameters();
        b.setPreferredAudioLanguage("ru")
                .setForceLowestBitrate(false)
                .setForceHighestSupportedBitrate(false)
                .clearVideoSizeConstraints()
                .setMaxVideoBitrate(Integer.MAX_VALUE);
        switch (q) {
            case 0: // Low — lowest variant, cap at 480p for weak links
                b.setForceLowestBitrate(true).setMaxVideoSize(854, 480);
                break;
            case 1: // Auto — pure adaptive HLS ABR (starts fast, ramps up automatically)
                break;
            case 2: // High — unlimited
                b.setForceHighestSupportedBitrate(true);
                break;
        }
        ts.setParameters(b.build());
    }

    private Quality() {}
}
