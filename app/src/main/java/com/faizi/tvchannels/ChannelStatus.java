package com.faizi.tvchannels;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Remembers which stream URLs work ("ok") or don't ("bad"), with timestamps,
 * so dead channels can be auto-hidden and re-checked occasionally.
 */
public class ChannelStatus {

    public static final int UNKNOWN = -1;
    public static final int BAD = 0;
    public static final int OK = 1;

    // Re-probe a "bad" channel after 5 minutes (may recover quickly); re-probe "ok" after 1 day.
    private static final long BAD_TTL = 5L * 60 * 1000;        // 5 minutes
    private static final long OK_TTL = 24L * 3600 * 1000;      // 1 day

    // Bump when probe/error semantics change so old (possibly wrong) marks are cleared once.
    private static final int SCHEMA = 7;

    private final SharedPreferences prefs;

    public ChannelStatus(Context ctx) {
        prefs = ctx.getSharedPreferences("channel_status", Context.MODE_PRIVATE);
        if (prefs.getInt("schema", 0) != SCHEMA) {
            // Wipe cached statuses when schema changes (e.g., new playlist or probe semantics).
            prefs.edit().clear().putInt("schema", SCHEMA).apply();
        }
    }

    private static String key(String url) {
        return "s_" + Integer.toHexString(url.hashCode());
    }

    /** Returns OK/BAD/UNKNOWN, treating stale entries as UNKNOWN (needs re-check). */
    public int get(String url) {
        String v = prefs.getString(key(url), null);
        if (v == null) return UNKNOWN;
        int sep = v.indexOf(':');
        if (sep < 0) return UNKNOWN;
        try {
            int state = Integer.parseInt(v.substring(0, sep));
            long when = Long.parseLong(v.substring(sep + 1));
            long age = System.currentTimeMillis() - when;
            if (state == BAD && age > BAD_TTL) return UNKNOWN;
            if (state == OK && age > OK_TTL) return UNKNOWN;
            return state;
        } catch (Exception e) {
            return UNKNOWN;
        }
    }

    public void set(String url, int state) {
        prefs.edit()
                .putString(key(url), state + ":" + System.currentTimeMillis())
                .apply();
    }

    public void setOk(String url) { set(url, OK); }
    public void setBad(String url) { set(url, BAD); }

    /** Clears all cached BAD marks while preserving OK entries and the schema version. */
    public void clearBad() {
        SharedPreferences.Editor ed = prefs.edit();
        String badPrefix = BAD + ":";
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            Object val = entry.getValue();
            if (val instanceof String && ((String) val).startsWith(badPrefix)) {
                ed.remove(entry.getKey());
            }
        }
        ed.apply();
    }
}
