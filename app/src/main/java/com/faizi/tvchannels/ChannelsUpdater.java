package com.faizi.tvchannels;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Periodically downloads the latest verified channels.m3u from GitHub raw content
 * so channel list updates and new category tabs arrive without rebuilding the APK.
 */
public final class ChannelsUpdater {

    private static final String[] REMOTE_URLS = {
            "https://gcore.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@main/app/src/main/assets/channels.m3u",
            "https://cdn.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@main/app/src/main/assets/channels.m3u",
            "https://raw.githubusercontent.com/MaximMashnev/ru-tv-channels/main/app/src/main/assets/channels.m3u"
    };
    private static final String CACHE_FILE = "channels_remote.m3u";
    private static final String PREF_TS = "channels_ts";
    private static final long REFRESH_INTERVAL_MS = 12L * 3600_000L;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int MIN_VALID_CHANNELS = 5;
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";

    private static final AtomicBoolean running = new AtomicBoolean(false);

    /** Returns the cached remote playlist file if present and readable, otherwise null. */
    public static File loadRemoteFile(Context ctx) {
        if (ctx == null) return null;
        File f = new File(ctx.getApplicationContext().getFilesDir(), CACHE_FILE);
        return (f.exists() && f.canRead() && f.length() > 0L) ? f : null;
    }

    /** Downloads channels.m3u from GitHub in the background; invokes onChanged only on real change. */
    public static void refreshAsync(Context ctx, boolean force, final Runnable onChanged) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        final SharedPreferences prefs = appCtx.getSharedPreferences("prefs", Context.MODE_PRIVATE);
        final File cacheFile = new File(appCtx.getFilesDir(), CACHE_FILE);
        long now = System.currentTimeMillis();
        long lastTs = prefs.getLong(PREF_TS, 0L);
        long age = now - lastTs;
        if (!force && cacheFile.exists() && age >= 0L && age < REFRESH_INTERVAL_MS) {
            return;
        }
        if (!running.compareAndSet(false, true)) return;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    TlsSetup.install(appCtx);
                    byte[] remoteBytes = null;
                    for (String url : REMOTE_URLS) {
                        byte[] candidate = downloadBytes(url, MAX_BYTES);
                        if (candidate == null || candidate.length == 0) continue;
                        String text = new String(candidate, "UTF-8");
                        if (!text.contains("#EXTM3U")) continue;
                        List<Channel> parsed = M3uParser.parse(new BufferedReader(
                                new InputStreamReader(new ByteArrayInputStream(candidate), "UTF-8")));
                        if (parsed.size() >= MIN_VALID_CHANNELS) {
                            remoteBytes = candidate;
                            break;
                        }
                    }
                    if (remoteBytes == null) return;

                    byte[] currentBytes = readCurrentBaseline(appCtx, cacheFile);
                    prefs.edit().putLong(PREF_TS, System.currentTimeMillis()).apply();
                    if (currentBytes != null && Arrays.equals(remoteBytes, currentBytes)) {
                        return; // Unchanged — no disk write or UI reload needed.
                    }

                    if (writeAtomic(cacheFile, remoteBytes) && onChanged != null) {
                        new Handler(Looper.getMainLooper()).post(onChanged);
                    }
                } catch (Exception ignored) {
                } finally {
                    running.set(false);
                }
            }
        }, "channels-updater");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static byte[] readCurrentBaseline(Context appCtx, File cacheFile) {
        if (cacheFile.exists()) {
            return readStreamLimited(safeFileInput(cacheFile), MAX_BYTES);
        }
        try {
            return readStreamLimited(appCtx.getAssets().open("channels.m3u"), MAX_BYTES);
        } catch (Exception e) {
            return null;
        }
    }

    private static InputStream safeFileInput(File f) {
        try {
            return new FileInputStream(f);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readStreamLimited(InputStream in, int maxBytes) {
        if (in == null) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] downloadBytes(String url, int maxBytes) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            String currentUrl = url;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URL parsed = new URL(currentUrl);
                String proto = parsed.getProtocol().toLowerCase(Locale.US);
                if (!"http".equals(proto) && !"https".equals(proto)) return null;

                c = (HttpURLConnection) parsed.openConnection();
                c.setRequestMethod("GET");
                c.setRequestProperty("User-Agent", BROWSER_UA);
                c.setConnectTimeout(12_000);
                c.setReadTimeout(20_000);
                c.setInstanceFollowRedirects(false);

                int code = c.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    c = null;
                    if (loc == null || loc.trim().length() == 0 || hop == MAX_REDIRECTS) return null;
                    currentUrl = new URL(parsed, loc.trim()).toString();
                    continue;
                }
                if (code < 200 || code >= 300) return null;
                in = c.getInputStream();
                byte[] data = readStreamLimited(in, maxBytes);
                in = null;
                return data;
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
            if (c != null) c.disconnect();
        }
    }

    private static boolean writeAtomic(File target, byte[] bytes) {
        File tmp = new File(target.getParentFile(), CACHE_FILE + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(bytes);
            out.flush();
            out.close();
            out = null;
            if (!tmp.renameTo(target)) {
                if (target.exists()) target.delete();
                if (!tmp.renameTo(target)) {
                    if (tmp.exists()) tmp.delete();
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            if (tmp.exists()) tmp.delete();
            return false;
        } finally {
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }

    private ChannelsUpdater() {}
}
