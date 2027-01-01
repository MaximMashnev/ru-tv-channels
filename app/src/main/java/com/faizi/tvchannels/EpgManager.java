package com.faizi.tvchannels;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * Ultra-lightweight streaming XMLTV EPG loader and cache for Android 4.4+.
 * Zero external dependencies: uses Android's built-in XmlPullParser and GZIPInputStream.
 */
public final class EpgManager {

    public static final class Program {
        public final long startMs;
        public final long stopMs;
        public final String title;

        public Program(long startMs, long stopMs, String title) {
            this.startMs = startMs;
            this.stopMs = stopMs;
            this.title = title;
        }
    }

    public static final class NowNext {
        public final Program now;
        public final Program next;

        public NowNext(Program now, Program next) {
            this.now = now;
            this.next = next;
        }
    }

    private static final String CACHE_NAME = "epg_cache.tsv";
    private static final String DL_TMP_NAME = "epg_dl.xml.gz.tmp";
    private static final String PREF_TS = "epg_ts";
    private static final long REFRESH_INTERVAL_MS = 6L * 3600_000L;
    private static final long RETRY_BACKOFF_MS = 30_000L;
    private static final long PAST_WINDOW_MS = 3600_000L;
    private static final long FUTURE_WINDOW_MS = 24L * 3600_000L;
    private static final int MAX_REDIRECTS = 5;
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";
    // HTTP first to avoid TLS handshake issues on KitKat for a public read-only TV guide.
    private static final String[] EPG_URLS = {
            "http://programtv.ru/xmltv.xml.gz",
            "https://programtv.ru/xmltv.xml.gz"
    };

    private static final Map<String, String> ALIASES = new HashMap<>();
    static {
        ALIASES.put("первыйканал", "первый");
        ALIASES.put("россиякультура", "культура");
        ALIASES.put("россияк", "культура");
        ALIASES.put("культура", "культура");
        ALIASES.put("матч", "матч");
        ALIASES.put("матчтв", "матч");
        ALIASES.put("твц", "твцентр");
        ALIASES.put("твцентр", "твцентр");
        ALIASES.put("спас", "спас");
        ALIASES.put("пятница", "пятница");
        ALIASES.put("москва24", "москва24");
        ALIASES.put("рен", "рен");
        ALIASES.put("мир24", "мир24");
        ALIASES.put("мир", "мир");
        ALIASES.put("россия24", "россия24");
        ALIASES.put("россия1", "россия1");
        ALIASES.put("2х2", "2x2");
        ALIASES.put("че", "че");
        ALIASES.put("рбк", "рбк");
        ALIASES.put("ю", "ю");
        ALIASES.put("суббота", "суббота");
        ALIASES.put("стсlove", "стсlove");
        ALIASES.put("тнт4", "тнт4");
    }

    private static final Comparator<Program> BY_START = new Comparator<Program>() {
        @Override
        public int compare(Program a, Program b) {
            return a.startMs < b.startMs ? -1 : (a.startMs > b.startMs ? 1 : 0);
        }
    };

    private static final ThreadLocal<SimpleDateFormat> TIME_FMT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("HH:mm", Locale.getDefault());
        }
    };
    private static final ConcurrentHashMap<String, String> NORM_CACHE = new ConcurrentHashMap<>();
    private static final AtomicBoolean loading = new AtomicBoolean(false);
    private static volatile long lastAttemptMs;
    private static final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private static volatile Map<String, List<Program>> data = Collections.emptyMap();

    /** Returns true if no EPG programme entries are currently loaded in memory. */
    public static boolean isEmpty() {
        return data.isEmpty();
    }

    /** Returns true while a background EPG download/parse is in progress. */
    public static boolean isLoading() {
        return loading.get();
    }

    /** Registers a callback invoked on the main thread after fresh EPG data is loaded. */
    public static void addListener(Runnable listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    /** Unregisters a previously registered EPG update listener. */
    public static void removeListener(Runnable listener) {
        if (listener != null) listeners.remove(listener);
    }

    /** Normalizes a channel name for matching playlist entries to XMLTV display-names. */
    public static String norm(String name) {
        if (name == null) return "";
        String cached = NORM_CACHE.get(name);
        if (cached != null) return cached;
        String result = computeNorm(name);
        NORM_CACHE.put(name, result);
        return result;
    }

    private static String computeNorm(String name) {
        String s = name.toLowerCase(Locale.ROOT).replace('ё', 'е');
        s = stripBracketed(s, '(', ')');
        s = stripBracketed(s, '[', ']');

        StringBuilder rawBuf = new StringBuilder(s.length());
        StringBuilder tokBuf = new StringBuilder(s.length());
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                rawBuf.append(c);
                tokBuf.append(c);
            } else if (tokBuf.length() > 0) {
                tokens.add(tokBuf.toString());
                tokBuf.setLength(0);
            }
        }
        if (tokBuf.length() > 0) tokens.add(tokBuf.toString());

        String raw = rawBuf.toString();
        String aliasedRaw = ALIASES.get(raw);
        if (aliasedRaw != null) return aliasedRaw;

        StringBuilder filtered = new StringBuilder(raw.length());
        boolean onlyDigits = true;
        int keptCount = 0;
        for (String t : tokens) {
            if ("hd".equals(t) || "sd".equals(t) || "fhd".equals(t) || "uhd".equals(t)
                    || "тв".equals(t) || "tv".equals(t) || "tb".equals(t)) {
                continue;
            }
            filtered.append(t);
            keptCount++;
            for (int i = 0; i < t.length(); i++) {
                if (!Character.isDigit(t.charAt(i))) {
                    onlyDigits = false;
                    break;
                }
            }
        }

        // Preserve "ТВ" for channels like "ТВ-3" or "ТВ 1000" where stripping leaves only digits.
        String result = (keptCount == 0 || onlyDigits) ? raw : filtered.toString();
        String aliased = ALIASES.get(result);
        return aliased != null ? aliased : result;
    }

    private static String stripBracketed(String s, char open, char close) {
        StringBuilder sb = new StringBuilder(s.length());
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == open) {
                depth++;
            } else if (c == close) {
                if (depth > 0) depth--;
                sb.append(' ');
            } else if (depth == 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Loads cached EPG entries from epg_cache.tsv into memory (no-op if already loaded). */
    public static void loadCache(Context ctx) {
        if (ctx == null || !data.isEmpty()) return;
        File file = new File(ctx.getApplicationContext().getCacheDir(), CACHE_NAME);
        if (!file.exists()) return;
        BufferedReader r = null;
        try {
            long minStop = System.currentTimeMillis() - PAST_WINDOW_MS;
            Map<String, List<Program>> map = new HashMap<>();
            r = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"), 8192);
            String line;
            while ((line = r.readLine()) != null) {
                int t1 = line.indexOf('\t');
                if (t1 <= 0) continue;
                int t2 = line.indexOf('\t', t1 + 1);
                if (t2 <= t1 + 1) continue;
                int t3 = line.indexOf('\t', t2 + 1);
                if (t3 <= t2 + 1 || t3 + 1 >= line.length()) continue;
                String key = line.substring(0, t1);
                long startMs = parseLongSafe(line, t1 + 1, t2);
                long stopMs = parseLongSafe(line, t2 + 1, t3);
                if (startMs <= 0 || stopMs < minStop) continue;
                String title = line.substring(t3 + 1);
                List<Program> list = map.get(key);
                if (list == null) {
                    list = new ArrayList<>();
                    map.put(key, list);
                }
                list.add(new Program(startMs, stopMs, title));
            }
            for (List<Program> list : map.values()) {
                Collections.sort(list, BY_START);
            }
            data = map;
        } catch (Exception ignored) {
        } finally {
            if (r != null) {
                try { r.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** Refreshes XMLTV EPG in the background if cache is missing, empty, or stale. */
    public static void refreshAsync(Context ctx, List<Channel> channels, final Runnable onUpdated) {
        startRefresh(ctx, channels, onUpdated, false);
    }

    /** Forces an immediate background EPG refresh, bypassing cache age and retry backoff. */
    public static void forceRefreshAsync(Context ctx, List<Channel> channels, final Runnable onUpdated) {
        startRefresh(ctx, channels, onUpdated, true);
    }

    private static void startRefresh(Context ctx, List<Channel> channels,
                                     final Runnable onUpdated, boolean force) {
        if (ctx == null || channels == null || channels.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext();
        final SharedPreferences prefs = appCtx.getSharedPreferences("prefs", Context.MODE_PRIVATE);
        final File cacheFile = new File(appCtx.getCacheDir(), CACHE_NAME);
        long now = System.currentTimeMillis();
        long lastTs = prefs.getLong(PREF_TS, 0L);
        long age = now - lastTs;
        if (!force && !data.isEmpty() && cacheFile.exists()
                && age >= 0L && age < REFRESH_INTERVAL_MS) {
            return;
        }
        if (!force && data.isEmpty() && lastAttemptMs > 0L
                && now - lastAttemptMs >= 0L && now - lastAttemptMs < RETRY_BACKOFF_MS) {
            return;
        }
        if (!loading.compareAndSet(false, true)) return;
        lastAttemptMs = now;

        final Set<String> wantedNorms = new HashSet<>();
        for (Channel c : channels) {
            String n = norm(c.name);
            if (n.length() > 0) wantedNorms.add(n);
        }
        if (wantedNorms.isEmpty()) {
            loading.set(false);
            return;
        }

        final File gzTmp = new File(appCtx.getCacheDir(), DL_TMP_NAME);
        notifyListeners(onUpdated);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Map<String, List<Program>> parsed = fetchAndParse(wantedNorms, gzTmp);
                    if (parsed != null && !parsed.isEmpty()) {
                        writeCacheAtomic(cacheFile, parsed);
                        data = parsed;
                        prefs.edit().putLong(PREF_TS, System.currentTimeMillis()).apply();
                    }
                } catch (Exception ignored) {
                } finally {
                    if (gzTmp.exists()) gzTmp.delete();
                    loading.set(false);
                    notifyListeners(onUpdated);
                }
            }
        }, "epg-refresh");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void notifyListeners(final Runnable onUpdated) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (onUpdated != null && !listeners.contains(onUpdated)) {
                    onUpdated.run();
                }
                for (Runnable listener : listeners) {
                    listener.run();
                }
            }
        });
    }

    private static Map<String, List<Program>> fetchAndParse(Set<String> wantedNorms, File gzTmp) {
        for (String url : EPG_URLS) {
            HttpURLConnection c = null;
            InputStream httpIn = null;
            FileOutputStream fileOut = null;
            InputStream gzIn = null;
            try {
                // Download compressed XMLTV to a local temp file first so slow parsing
                // on older KitKat CPUs never hits a socket read timeout mid-stream.
                c = openWithRedirects(url);
                if (c == null) continue;
                httpIn = new BufferedInputStream(c.getInputStream(), 16384);
                fileOut = new FileOutputStream(gzTmp);
                byte[] buf = new byte[16384];
                int n;
                long total = 0L;
                while ((n = httpIn.read(buf)) != -1) {
                    fileOut.write(buf, 0, n);
                    total += n;
                }
                fileOut.flush();
                fileOut.close();
                fileOut = null;
                httpIn.close();
                httpIn = null;
                c.disconnect();
                c = null;
                if (total <= 0L) continue;

                gzIn = new GZIPInputStream(new BufferedInputStream(new FileInputStream(gzTmp), 16384));
                Map<String, List<Program>> parsed = parseXmltv(gzIn, wantedNorms);
                if (!parsed.isEmpty()) return parsed;
            } catch (Exception ignored) {
            } finally {
                if (gzIn != null) {
                    try { gzIn.close(); } catch (Exception ignored) {}
                }
                if (fileOut != null) {
                    try { fileOut.close(); } catch (Exception ignored) {}
                }
                if (httpIn != null) {
                    try { httpIn.close(); } catch (Exception ignored) {}
                }
                if (c != null) c.disconnect();
                if (gzTmp.exists()) gzTmp.delete();
            }
        }
        return null;
    }

    private static HttpURLConnection openWithRedirects(String url) throws Exception {
        String currentUrl = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL parsed = new URL(currentUrl);
            String proto = parsed.getProtocol().toLowerCase(Locale.US);
            if (!"http".equals(proto) && !"https".equals(proto)) return null;

            HttpURLConnection c = (HttpURLConnection) parsed.openConnection();
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", BROWSER_UA);
            c.setConnectTimeout(12_000);
            c.setReadTimeout(25_000);
            c.setInstanceFollowRedirects(false);

            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.trim().length() == 0 || hop == MAX_REDIRECTS) return null;
                currentUrl = new URL(parsed, loc.trim()).toString();
                continue;
            }
            if (code >= 200 && code < 300) return c;
            c.disconnect();
            return null;
        }
        return null;
    }

    private static Map<String, List<Program>> parseXmltv(InputStream in, Set<String> wantedNorms)
            throws Exception {
        long now = System.currentTimeMillis();
        long minStop = now - PAST_WINDOW_MS;
        long maxStart = now + FUTURE_WINDOW_MS;

        Map<String, String> idToNorm = new HashMap<>();
        Map<String, List<Program>> out = new HashMap<>();

        XmlPullParser p = Xml.newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(new InputStreamReader(in, "UTF-8"));

        String curChannelId = null;
        boolean inDisplayName = false;

        String curProgNorm = null;
        long curProgStart = 0L;
        long curProgStop = 0L;
        boolean inTitle = false;
        boolean titleCaptured = false;

        StringBuilder textBuf = new StringBuilder(64);
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if ("channel".equals(tag)) {
                    curChannelId = p.getAttributeValue(null, "id");
                } else if (curChannelId != null && "display-name".equals(tag)) {
                    inDisplayName = true;
                    textBuf.setLength(0);
                } else if ("programme".equals(tag)) {
                    curProgNorm = null;
                    titleCaptured = false;
                    String chId = p.getAttributeValue(null, "channel");
                    String n = chId != null ? idToNorm.get(chId) : null;
                    if (n != null) {
                        long startMs = parseXmltvTime(p.getAttributeValue(null, "start"));
                        long stopMs = parseXmltvTime(p.getAttributeValue(null, "stop"));
                        if (startMs > 0 && stopMs > minStop && startMs < maxStart && stopMs > startMs) {
                            curProgNorm = n;
                            curProgStart = startMs;
                            curProgStop = stopMs;
                        }
                    }
                } else if (curProgNorm != null && !titleCaptured && "title".equals(tag)) {
                    inTitle = true;
                    textBuf.setLength(0);
                }
            } else if (event == XmlPullParser.TEXT) {
                if (inDisplayName || inTitle) {
                    String txt = p.getText();
                    if (txt != null) textBuf.append(txt);
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = p.getName();
                if (inDisplayName && "display-name".equals(tag)) {
                    inDisplayName = false;
                    if (curChannelId != null && !idToNorm.containsKey(curChannelId)) {
                        String n = norm(textBuf.toString());
                        if (wantedNorms.contains(n)) {
                            idToNorm.put(curChannelId, n);
                        }
                    }
                } else if ("channel".equals(tag)) {
                    curChannelId = null;
                    inDisplayName = false;
                } else if (inTitle && "title".equals(tag)) {
                    inTitle = false;
                    titleCaptured = true;
                    String title = sanitizeTitle(textBuf.toString());
                    if (curProgNorm != null && title.length() > 0) {
                        List<Program> list = out.get(curProgNorm);
                        if (list == null) {
                            list = new ArrayList<>();
                            out.put(curProgNorm, list);
                        }
                        if (!hasStart(list, curProgStart)) {
                            list.add(new Program(curProgStart, curProgStop, title));
                        }
                    }
                } else if ("programme".equals(tag)) {
                    curProgNorm = null;
                    inTitle = false;
                    titleCaptured = false;
                }
            }
            event = p.next();
        }

        for (List<Program> list : out.values()) {
            Collections.sort(list, BY_START);
        }
        return out;
    }

    private static boolean hasStart(List<Program> list, long startMs) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).startMs == startMs) return true;
        }
        return false;
    }

    private static String sanitizeTitle(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append((c == '\t' || c == '\r' || c == '\n') ? ' ' : c);
        }
        return sb.toString().trim();
    }

    private static void writeCacheAtomic(File cacheFile, Map<String, List<Program>> map) {
        File tmp = new File(cacheFile.getParentFile(), CACHE_NAME + ".tmp");
        BufferedWriter w = null;
        try {
            w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"), 8192);
            for (Map.Entry<String, List<Program>> e : map.entrySet()) {
                String key = e.getKey();
                for (Program prog : e.getValue()) {
                    w.write(key);
                    w.write('\t');
                    w.write(Long.toString(prog.startMs));
                    w.write('\t');
                    w.write(Long.toString(prog.stopMs));
                    w.write('\t');
                    w.write(prog.title);
                    w.write('\n');
                }
            }
            w.flush();
            w.close();
            w = null;
            if (!tmp.renameTo(cacheFile)) {
                if (cacheFile.exists()) cacheFile.delete();
                tmp.renameTo(cacheFile);
            }
        } catch (Exception ignored) {
            if (tmp.exists()) tmp.delete();
        } finally {
            if (w != null) {
                try { w.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** Allocation-free XMLTV timestamp parser for "yyyyMMddHHmmss [±HHMM|Z]". */
    static long parseXmltvTime(String s) {
        if (s == null || s.length() < 14) return 0L;
        int year = digits(s, 0, 4);
        int month = digits(s, 4, 2);
        int day = digits(s, 6, 2);
        int hour = digits(s, 8, 2);
        int min = digits(s, 10, 2);
        int sec = digits(s, 12, 2);
        if (year < 1970 || month < 1 || month > 12 || day < 1 || day > 31
                || hour < 0 || hour > 23 || min < 0 || min > 59 || sec < 0 || sec > 59) {
            return 0L;
        }
        long offsetMs = 0L;
        int i = 14;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        if (i < s.length()) {
            char signCh = s.charAt(i);
            if (signCh == '+' || signCh == '-') {
                int sign = (signCh == '+') ? 1 : -1;
                int tzH = digits(s, i + 1, 2);
                int mIdx = (i + 3 < s.length() && s.charAt(i + 3) == ':') ? i + 4 : i + 3;
                int tzM = digits(s, mIdx, 2);
                if (tzH >= 0 && tzM >= 0) {
                    offsetMs = sign * (tzH * 3600L + tzM * 60L) * 1000L;
                }
            }
        }
        long days = daysFromCivil(year, month, day);
        return (days * 86400L + hour * 3600L + min * 60L + sec) * 1000L - offsetMs;
    }

    private static int digits(String s, int start, int count) {
        if (start < 0 || start + count > s.length()) return -1;
        int v = 0;
        for (int i = 0; i < count; i++) {
            int d = s.charAt(start + i) - '0';
            if (d < 0 || d > 9) return -1;
            v = v * 10 + d;
        }
        return v;
    }

    private static long parseLongSafe(String s, int start, int end) {
        long v = 0L;
        for (int i = start; i < end; i++) {
            int d = s.charAt(i) - '0';
            if (d < 0 || d > 9) return 0L;
            v = v * 10L + d;
        }
        return v;
    }

    private static long daysFromCivil(int y, int m, int d) {
        int yy = y - (m <= 2 ? 1 : 0);
        int era = (yy >= 0 ? yy : yy - 399) / 400;
        int yoe = yy - era * 400;
        int doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        int doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097L + doe - 719468L;
    }

    /** Returns the current and next programme for the given channel name, or null. */
    public static NowNext getNowNext(String channelName) {
        if (channelName == null) return null;
        List<Program> list = data.get(norm(channelName));
        if (list == null || list.isEmpty()) return null;
        long nowMs = System.currentTimeMillis();
        Program current = null;
        Program next = null;
        for (int i = 0; i < list.size(); i++) {
            Program p = list.get(i);
            if (p.startMs <= nowMs && nowMs < p.stopMs) {
                current = p;
                if (i + 1 < list.size()) next = list.get(i + 1);
                break;
            } else if (p.startMs > nowMs) {
                next = p;
                break;
            }
        }
        if (current == null && next == null) return null;
        return new NowNext(current, next);
    }

    /** Formats epoch millis as local HH:mm. */
    public static String formatTime(long ms) {
        SimpleDateFormat fmt = TIME_FMT.get();
        return fmt != null ? fmt.format(new Date(ms)) : "";
    }

    private EpgManager() {}
}
