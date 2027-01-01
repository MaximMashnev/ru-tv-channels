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
 * Checks instant/low-latency jsDelivr immutable OTA tags (and GitHub Releases API on Android 5+)
 * for newer APKs and launches the system package installer cleanly on Android 4.4–15.
 */
public final class AppUpdater {

    private static final String GITHUB_API_LATEST =
            "https://api.github.com/repos/MaximMashnev/ru-tv-channels/releases/latest";
    private static final String JSD_INDEX_HTTP =
            "http://data.jsdelivr.com/v1/packages/gh/MaximMashnev/ru-tv-channels";
    private static final String JSD_INDEX_HTTPS =
            "https://data.jsdelivr.com/v1/packages/gh/MaximMashnev/ru-tv-channels";
    private static final String JSD_GCORE_PREFIX =
            "https://gcore.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@";
    private static final String JSD_CDN_PREFIX =
            "https://cdn.jsdelivr.net/gh/MaximMashnev/ru-tv-channels@";
    private static final String OTA_JSON_GCORE = JSD_GCORE_PREFIX + "ota/latest.json";
    private static final String OTA_JSON_CDN = JSD_CDN_PREFIX + "ota/latest.json";
    private static final String OTA_APK_GCORE = JSD_GCORE_PREFIX + "ota/ru-tv-channels.apk";
    private static final String OTA_APK_CDN = JSD_CDN_PREFIX + "ota/ru-tv-channels.apk";

    private static final String MIME_APK = "application/vnd.android.package-archive";
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_JSON_BYTES = 512 * 1024;
    private static final int MAX_APK_BYTES = 25 * 1024 * 1024;
    private static final int MAX_VERSION_CODE_PROBE = 15;
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";

    private static final AtomicBoolean checking = new AtomicBoolean(false);
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static volatile boolean checkedThisSession;

    /** Checks OTA immutable tags / GitHub latest release. Auto checks run once per cold launch. */
    public static void checkAsync(final Activity activity, final boolean manual) {
        if (activity == null) return;
        if (!manual && checkedThisSession) return;
        if (!checking.compareAndSet(false, true)) return;
        if (!manual) checkedThisSession = true;

        final Context appCtx = activity.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final String localVersion = readLocalVersion(appCtx);
        final int localVersionCode = readLocalVersionCode(appCtx);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String[] lastErr = new String[]{null};
                int[] httpStatus = new int[]{0};
                try {
                    TlsSetup.install(appCtx);
                    boolean reachedServer = false;
                    String foundTag = null;
                    String foundBody = "";
                    List<String> candidateUrls = new ArrayList<>();

                    // Path 1: GitHub Releases API (Android 5+ supports modern TLS ciphers directly)
                    if (Build.VERSION.SDK_INT >= 21) {
                        String json = fetchTextWithStatus(
                                GITHUB_API_LATEST, "application/vnd.github+json", httpStatus, lastErr);
                        if (json != null) {
                            try {
                                JSONObject obj = new JSONObject(json);
                                if (obj.has("tag_name")) {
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
                                    if (tag.length() > 0 && apkUrl != null && isAllowedApkUrl(apkUrl)) {
                                        reachedServer = true;
                                        foundTag = tag;
                                        foundBody = body;
                                        candidateUrls.add(apkUrl);
                                    }
                                }
                            } catch (Exception parseEx) {
                                lastErr[0] = parseEx.getClass().getSimpleName();
                            }
                        }
                    }

                    // Path 2: jsDelivr package version index (5-min TTL, plain HTTP for KitKat)
                    if (foundTag == null) {
                        String indexJson = null;
                        if (Build.VERSION.SDK_INT < 21) {
                            indexJson = fetchTextWithStatus(JSD_INDEX_HTTP, null, httpStatus, lastErr);
                        } else {
                            indexJson = fetchTextWithStatus(JSD_INDEX_HTTPS, null, httpStatus, lastErr);
                            if (indexJson == null) {
                                indexJson = fetchTextWithStatus(JSD_INDEX_HTTP, null, httpStatus, lastErr);
                            }
                        }
                        if (indexJson != null) {
                            try {
                                JSONObject obj = new JSONObject(indexJson);
                                JSONArray versions = obj.optJSONArray("versions");
                                if (versions != null) {
                                    reachedServer = true;
                                    String bestVer = null;
                                    for (int i = 0; i < versions.length(); i++) {
                                        JSONObject vObj = versions.optJSONObject(i);
                                        if (vObj == null) continue;
                                        String ver = vObj.optString("version", "").trim();
                                        if (ver.length() == 0 || ver.endsWith("-ch")) continue;
                                        if (bestVer == null || isNewerVersion(ver, bestVer)) {
                                            bestVer = ver;
                                        }
                                    }
                                    if (bestVer != null && isNewerVersion(bestVer, localVersion)) {
                                        String tagRef = bestVer.startsWith("v") ? bestVer : ("v" + bestVer);
                                        String[] otaTagUrls = {
                                                JSD_GCORE_PREFIX + "ota-" + tagRef + "/latest.json",
                                                JSD_CDN_PREFIX + "ota-" + tagRef + "/latest.json"
                                        };
                                        for (String jsonUrl : otaTagUrls) {
                                            String json = fetchTextWithStatus(jsonUrl, null, httpStatus, lastErr);
                                            if (json == null) continue;
                                            List<String> parsedUrls = new ArrayList<>();
                                            String[] tagOut = new String[]{null};
                                            String[] notesOut = new String[]{""};
                                            if (parseOtaJson(json, parsedUrls, tagOut, notesOut)) {
                                                addUnique(parsedUrls, JSD_GCORE_PREFIX + "ota-" + tagRef + "/ru-tv-channels.apk");
                                                addUnique(parsedUrls, JSD_CDN_PREFIX + "ota-" + tagRef + "/ru-tv-channels.apk");
                                                addUnique(parsedUrls, OTA_APK_GCORE);
                                                addUnique(parsedUrls, OTA_APK_CDN);
                                                foundTag = tagOut[0];
                                                foundBody = notesOut[0];
                                                candidateUrls = parsedUrls;
                                                break;
                                            }
                                        }
                                    }
                                }
                            } catch (Exception parseEx) {
                                lastErr[0] = parseEx.getClass().getSimpleName();
                            }
                        }
                    }

                    // Path 3: 0-second instant monotonic versionCode tag probe (ota-<versionCode>)
                    if (foundTag == null && localVersionCode > 0) {
                        for (int code = localVersionCode + 1; code <= localVersionCode + MAX_VERSION_CODE_PROBE; code++) {
                            String probeUrl = JSD_GCORE_PREFIX + "ota-" + code + "/latest.json";
                            String json = fetchTextWithStatus(probeUrl, null, httpStatus, lastErr);
                            if (httpStatus[0] == HttpURLConnection.HTTP_NOT_FOUND) {
                                if (code == localVersionCode + 1) {
                                    reachedServer = true;
                                }
                                break;
                            }
                            if (json == null) {
                                break;
                            }
                            List<String> parsedUrls = new ArrayList<>();
                            String[] tagOut = new String[]{null};
                            String[] notesOut = new String[]{""};
                            if (parseOtaJson(json, parsedUrls, tagOut, notesOut)) {
                                reachedServer = true;
                                addUnique(parsedUrls, JSD_GCORE_PREFIX + "ota-" + code + "/ru-tv-channels.apk");
                                addUnique(parsedUrls, JSD_CDN_PREFIX + "ota-" + code + "/ru-tv-channels.apk");
                                addUnique(parsedUrls, OTA_APK_GCORE);
                                addUnique(parsedUrls, OTA_APK_CDN);
                                foundTag = tagOut[0];
                                foundBody = notesOut[0];
                                candidateUrls = parsedUrls;
                            } else {
                                break;
                            }
                        }
                    }

                    // Path 4: Legacy @ota branch fallback if nothing above could reach the server
                    if (!reachedServer && foundTag == null) {
                        String[] fallbackJsons = {OTA_JSON_GCORE, OTA_JSON_CDN};
                        for (String jsonUrl : fallbackJsons) {
                            String json = fetchTextWithStatus(jsonUrl, null, httpStatus, lastErr);
                            if (json == null) continue;
                            List<String> parsedUrls = new ArrayList<>();
                            String[] tagOut = new String[]{null};
                            String[] notesOut = new String[]{""};
                            if (parseOtaJson(json, parsedUrls, tagOut, notesOut)) {
                                reachedServer = true;
                                addUnique(parsedUrls, OTA_APK_GCORE);
                                addUnique(parsedUrls, OTA_APK_CDN);
                                foundTag = tagOut[0];
                                foundBody = notesOut[0];
                                candidateUrls = parsedUrls;
                                break;
                            }
                        }
                    }

                    if (foundTag != null && !candidateUrls.isEmpty() && isNewerVersion(foundTag, localVersion)) {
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
                    } else if (reachedServer) {
                        if (manual) {
                            postToast(mainHandler, appCtx,
                                    "Установлена последняя версия (" + localVersion + ")");
                        }
                    } else if (manual) {
                        String msg = (lastErr[0] != null && lastErr[0].length() > 0)
                                ? "Не удалось проверить обновления (" + lastErr[0] + ")"
                                : "Не удалось проверить обновления";
                        postToast(mainHandler, appCtx, msg);
                    }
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

    private static boolean parseOtaJson(String json, List<String> candidateUrls,
                                        String[] outTag, String[] outNotes) {
        try {
            JSONObject obj = new JSONObject(json);
            String tag = obj.optString("tag", "").trim();
            if (tag.length() == 0) return false;
            String notes = obj.optString("notes", "").trim();
            String singleUrl = obj.optString("url", "").trim();
            if (singleUrl.length() > 0 && isAllowedApkUrl(singleUrl)) {
                addUnique(candidateUrls, singleUrl);
            }
            JSONArray urls = obj.optJSONArray("urls");
            if (urls != null) {
                for (int i = 0; i < urls.length(); i++) {
                    String u = urls.optString(i, "").trim();
                    if (u.length() > 0 && isAllowedApkUrl(u)) {
                        addUnique(candidateUrls, u);
                    }
                }
            }
            outTag[0] = tag;
            outNotes[0] = notes;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isAllowedApkUrl(String u) {
        if (u == null) return false;
        return u.startsWith(JSD_GCORE_PREFIX)
                || u.startsWith(JSD_CDN_PREFIX)
                || u.startsWith("https://github.com/MaximMashnev/ru-tv-channels/")
                || u.startsWith("https://objects.githubusercontent.com/");
    }

    private static void addUnique(List<String> list, String value) {
        if (value != null && value.length() > 0 && !list.contains(value)) {
            list.add(value);
        }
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
            c = openWithRedirects(apkUrl, null, 15_000, 60_000, null, null);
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

    private static String fetchTextWithStatus(String url, String accept,
                                              int[] outStatus, String[] lastErr) {
        if (outStatus != null) outStatus[0] = 0;
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            c = openWithRedirects(url, accept, 12_000, 15_000, outStatus, lastErr);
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
                                                       int[] outStatus,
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
            c.setUseCaches(false);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("User-Agent", BROWSER_UA);
            if (accept != null) c.setRequestProperty("Accept", accept);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setInstanceFollowRedirects(false);

            int code = c.getResponseCode();
            if (outStatus != null) outStatus[0] = code;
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

    @SuppressWarnings("deprecation")
    private static int readLocalVersionCode(Context appCtx) {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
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
