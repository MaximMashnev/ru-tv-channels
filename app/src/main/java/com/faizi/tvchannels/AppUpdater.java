package com.faizi.tvchannels;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Checks KitKat-compatible jsDelivr OTA mirrors (with GitHub Releases API fallback)
 * for newer APKs and launches the system package installer cleanly on Android 4.4–15.
 */
public final class AppUpdater {

    private static final String[] CHECK_URLS = {
            "https://gcore.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@ota/latest.json",
            "https://cdn.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@ota/latest.json",
            "https://api.github.com/repos/MaximMashnev/ru-tv-channels/releases/latest"
    };
    private static final String OTA_APK_GCORE =
            "https://gcore.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@ota/ru-tv-channels.apk";
    private static final String OTA_APK_CDN =
            "https://cdn.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@ota/ru-tv-channels.apk";

    private static final String MIME_APK = "application/vnd.android.package-archive";
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_JSON_BYTES = 512 * 1024;
    private static final int MAX_APK_BYTES = 25 * 1024 * 1024;
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";

    private static final AtomicBoolean checking = new AtomicBoolean(false);
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static volatile boolean checkedThisSession;

    /** Checks OTA mirrors / GitHub latest release. Auto checks run once per cold launch. */
    public static void checkAsync(final Activity activity, final boolean manual) {
        if (activity == null) return;
        if (!manual && checkedThisSession) return;
        if (!checking.compareAndSet(false, true)) return;
        if (!manual) checkedThisSession = true;

        final Context appCtx = activity.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final String localVersion = readLocalVersion(appCtx);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String[] lastErr = new String[]{null};
                try {
                    TlsSetup.install(appCtx);
                    String foundTag = null;
                    String foundBody = "";
                    List<String> candidateUrls = new ArrayList<>();

                    for (String checkUrl : CHECK_URLS) {
                        String accept = checkUrl.contains("api.github.com")
                                ? "application/vnd.github+json" : null;
                        String json = fetchText(checkUrl, accept, lastErr);
                        if (json == null) continue;
                        try {
                            JSONObject obj = new JSONObject(json);
                            if (obj.has("tag")) {
                                // jsDelivr ota/latest.json format
                                String tag = obj.optString("tag", "").trim();
                                String notes = obj.optString("notes", "").trim();
                                String url = obj.optString("url", "").trim();
                                if (tag.length() > 0) {
                                    foundTag = tag;
                                    foundBody = notes;
                                    candidateUrls.add(OTA_APK_GCORE);
                                    candidateUrls.add(OTA_APK_CDN);
                                    if (url.length() > 0 && !candidateUrls.contains(url)) {
                                        candidateUrls.add(url);
                                    }
                                    break;
                                }
                            } else if (obj.has("tag_name")) {
                                // GitHub Releases API format
                                String tag = obj.optString("tag_name", "").trim();
                                String body = obj.optString("body", "").trim();
                                JSONArray assets = obj.optJSONArray("assets");
                                String apkUrl = null;
                                if (assets != null) {
                                    for (int i = 0; i < assets.length(); i++) {
                                        JSONObject asset = assets.optJSONObject(i);
                                        if (asset == null) continue;
                                        String name = asset.optString("name", "");
                                        if (name.toLowerCase(Locale.US).endsWith(".apk")) {
                                            apkUrl = asset.optString("browser_download_url", "").trim();
                                            if (apkUrl.length() > 0) break;
                                        }
                                    }
                                }
                                if (tag.length() > 0 && apkUrl != null && apkUrl.length() > 0) {
                                    foundTag = tag;
                                    foundBody = body;
                                    candidateUrls.add(apkUrl);
                                    break;
                                }
                            }
                        } catch (Exception parseEx) {
                            lastErr[0] = parseEx.getClass().getSimpleName();
                        }
                    }

                    if (foundTag == null || candidateUrls.isEmpty()) {
                        if (manual) {
                            String msg = (lastErr[0] != null && lastErr[0].length() > 0)
                                    ? "Не удалось проверить обновления (" + lastErr[0] + ")"
                                    : "Не удалось проверить обновления";
                            postToast(mainHandler, appCtx, msg);
                        }
                        return;
                    }

                    if (!isNewerVersion(foundTag, localVersion)) {
                        if (manual) {
                            postToast(mainHandler, appCtx,
                                    "Установлена последняя версия (" + localVersion + ")");
                        }
                        return;
                    }

                    final String tagName = foundTag;
                    final String[] apkUrls = candidateUrls.toArray(new String[0]);
                    String summary = foundBody.length() > 0
                            ? foundBody : "Скачать и установить новую версию с GitHub?";
                    if (summary.length() > 280) {
                        summary = summary.substring(0, 277).trim() + "…";
                    }
                    final String message = summary;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            new AlertDialog.Builder(activity)
                                    .setTitle("Доступно обновление " + tagName)
                                    .setMessage(message)
                                    .setPositiveButton("Обновить", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int which) {
                                            downloadAndInstall(activity, apkUrls, tagName);
                                        }
                                    })
                                    .setNegativeButton("Позже", null)
                                    .show();
                        }
                    });
                } catch (Exception e) {
                    if (manual) {
                        postToast(mainHandler, appCtx,
                                "Не удалось проверить обновления (" + e.getClass().getSimpleName() + ")");
                    }
                } finally {
                    checking.set(false);
                }
            }
        }, "app-updater-check");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Downloads the release APK trying each candidate URL in order and launches PackageInstaller. */
    public static void downloadAndInstall(final Activity activity, final String[] apkUrls, final String tagName) {
        if (activity == null || apkUrls == null || apkUrls.length == 0) return;
        if (!downloading.compareAndSet(false, true)) return;

        final Context appCtx = activity.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        Toast.makeText(appCtx, "Скачивание обновления " + tagName + "…", Toast.LENGTH_LONG).show();

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    TlsSetup.install(appCtx);
                    File target = resolveInstallTarget(appCtx);
                    if (target == null) {
                        postToast(mainHandler, appCtx, "Не удалось скачать обновление");
                        return;
                    }

                    boolean ok = false;
                    for (String apkUrl : apkUrls) {
                        if (apkUrl == null || apkUrl.length() == 0) continue;
                        if (downloadSingleApk(apkUrl, target)) {
                            ok = true;
                            break;
                        }
                    }
                    if (!ok) {
                        postToast(mainHandler, appCtx, "Не удалось скачать обновление");
                        return;
                    }
                    if (Build.VERSION.SDK_INT < 24) {
                        target.setReadable(true, false);
                    }

                    final File installFile = target;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            launchInstaller(appCtx, installFile);
                        }
                    });
                } catch (Exception e) {
                    postToast(mainHandler, appCtx, "Не удалось скачать обновление");
                } finally {
                    downloading.set(false);
                }
            }
        }, "app-updater-dl");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static boolean downloadSingleApk(String apkUrl, File target) {
        File tmp = new File(target.getParentFile(), ApkFileProvider.FILE_NAME + ".tmp");
        HttpURLConnection c = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            c = openWithRedirects(apkUrl, null, 15_000, 60_000, null);
            if (c == null) return false;
            in = new BufferedInputStream(c.getInputStream(), 16384);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_APK_BYTES) return false;
                out.write(buf, 0, n);
            }
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            c.disconnect();
            c = null;

            if (total < 1024 || !hasZipMagic(tmp)) return false;
            if (target.exists()) target.delete();
            if (!tmp.renameTo(target)) return false;
            tmp = null;
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
            if (c != null) c.disconnect();
            if (tmp != null && tmp.exists()) tmp.delete();
        }
    }

    private static File resolveInstallTarget(Context appCtx) {
        if (Build.VERSION.SDK_INT >= 24) {
            return new File(appCtx.getCacheDir(), ApkFileProvider.FILE_NAME);
        }
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (downloads != null && (downloads.exists() || downloads.mkdirs()) && downloads.canWrite()) {
            return new File(downloads, ApkFileProvider.FILE_NAME);
        }
        File extFiles = appCtx.getExternalFilesDir(null);
        if (extFiles != null && (extFiles.exists() || extFiles.mkdirs())) {
            return new File(extFiles, ApkFileProvider.FILE_NAME);
        }
        return new File(appCtx.getCacheDir(), ApkFileProvider.FILE_NAME);
    }

    private static void launchInstaller(Context appCtx, File installFile) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            if (Build.VERSION.SDK_INT >= 24) {
                Uri contentUri = Uri.parse("content://" + appCtx.getPackageName()
                        + ".apkprovider/" + ApkFileProvider.FILE_NAME);
                intent.setDataAndType(contentUri, MIME_APK);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                intent.setDataAndType(Uri.fromFile(installFile), MIME_APK);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            appCtx.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(appCtx, "Не удалось скачать обновление", Toast.LENGTH_SHORT).show();
        }
    }

    private static boolean hasZipMagic(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] magic = new byte[4];
            int n = in.read(magic);
            return n == 4 && magic[0] == 0x50 && magic[1] == 0x4B
                    && magic[2] == 0x03 && magic[3] == 0x04;
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static String fetchText(String url, String accept, String[] lastErr) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            c = openWithRedirects(url, accept, 12_000, 15_000, lastErr);
            if (c == null) return null;
            in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_JSON_BYTES) {
                    if (lastErr != null) lastErr[0] = "TooLarge";
                    return null;
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception e) {
            if (lastErr != null) lastErr[0] = e.getClass().getSimpleName();
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
            if (c != null) c.disconnect();
        }
    }

    private static HttpURLConnection openWithRedirects(String url, String accept,
                                                       int connectMs, int readMs,
                                                       String[] lastErr) throws Exception {
        String currentUrl = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL parsed = new URL(currentUrl);
            String proto = parsed.getProtocol().toLowerCase(Locale.US);
            if (!"http".equals(proto) && !"https".equals(proto)) {
                if (lastErr != null) lastErr[0] = "BadProto";
                return null;
            }

            HttpURLConnection c = (HttpURLConnection) parsed.openConnection();
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", BROWSER_UA);
            if (accept != null) c.setRequestProperty("Accept", accept);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setInstanceFollowRedirects(false);

            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.trim().length() == 0 || hop == MAX_REDIRECTS) {
                    if (lastErr != null) lastErr[0] = "Redirect";
                    return null;
                }
                currentUrl = new URL(parsed, loc.trim()).toString();
                continue;
            }
            if (code >= 200 && code < 300) return c;
            if (lastErr != null) lastErr[0] = "HTTP " + code;
            c.disconnect();
            return null;
        }
        return null;
    }

    private static String readLocalVersion(Context appCtx) {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.0.0";
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    static boolean isNewerVersion(String remoteTag, String localVersion) {
        int[] r = parseVersionParts(remoteTag);
        int[] l = parseVersionParts(localVersion);
        int max = Math.max(r.length, l.length);
        for (int i = 0; i < max; i++) {
            int rv = i < r.length ? r[i] : 0;
            int lv = i < l.length ? l[i] : 0;
            if (rv != lv) return rv > lv;
        }
        return false;
    }

    private static int[] parseVersionParts(String raw) {
        if (raw == null) return new int[]{0};
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int dash = s.indexOf('-');
        if (dash >= 0) s = s.substring(0, dash);
        String[] tokens = s.split("\\.");
        int[] parts = new int[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            int val = 0;
            String tok = tokens[i].trim();
            for (int j = 0; j < tok.length(); j++) {
                int d = tok.charAt(j) - '0';
                if (d < 0 || d > 9) break;
                val = val * 10 + d;
            }
            parts[i] = val;
        }
        return parts;
    }

    private static void postToast(Handler h, final Context ctx, final String msg) {
        h.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private AppUpdater() {}
}
