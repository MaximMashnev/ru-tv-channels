package com.faizi.tvchannels;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public final class Reachability {

    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";

    private static final int MAX_REDIRECTS = 5;

    /**
     * Liveness probe. Returns a tri-state matching {@link ChannelStatus}:
     *   OK      — reachable and a real HLS playlist (or direct media stream),
     *   BAD     — the server DEFINITIVELY rejected it (4xx/5xx, or non-HLS content),
     *   UNKNOWN — we couldn't tell (timeout / connection error on a weak link).
     *
     * Follows redirects manually (up to 5 hops) so http <-> https cross-protocol
     * redirects work reliably on HttpURLConnection. Timeouts/IO errors return
     * UNKNOWN so a slow or lossy network never auto-hides working channels.
     * HTTPS uses the process-wide TLS factory from TlsSetup.
     */
    public static int check(String url) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            String currentUrl = url;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (isGeoBlockedUrl(currentUrl)) {
                    return ChannelStatus.BAD;
                }
                URL parsed = new URL(currentUrl);
                String proto = parsed.getProtocol().toLowerCase(Locale.US);
                if (!"http".equals(proto) && !"https".equals(proto)) {
                    return ChannelStatus.BAD;
                }

                c = (HttpURLConnection) parsed.openConnection();
                c.setRequestMethod("GET");
                c.setRequestProperty("User-Agent", BROWSER_UA);
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setInstanceFollowRedirects(false);

                int code = c.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = c.getHeaderField("Location");
                    c.disconnect();
                    c = null;
                    if (location == null || location.trim().length() == 0) {
                        return ChannelStatus.UNKNOWN;
                    }
                    String nextUrl = new URL(parsed, location.trim()).toString();
                    if (isGeoBlockedUrl(nextUrl)) {
                        return ChannelStatus.BAD;
                    }
                    if (hop == MAX_REDIRECTS) {
                        return ChannelStatus.UNKNOWN;
                    }
                    currentUrl = nextUrl;
                    continue;
                }

                if (code >= 500) return ChannelStatus.UNKNOWN; // temporary CDN/server glitch — don't hide
                if (code >= 400) return ChannelStatus.BAD;     // 403/404/410 -> hide for 5 min
                if (code < 200 || code >= 300) return ChannelStatus.UNKNOWN;

                String ct = c.getContentType();
                String ctLow = ct != null ? ct.toLowerCase(Locale.US) : "";
                String pathLow = parsed.getPath() != null ? parsed.getPath().toLowerCase(Locale.US) : "";
                String urlLow = currentUrl.toLowerCase(Locale.US);

                boolean looksHls = ctLow.contains("mpegurl")
                        || ctLow.contains("m3u")
                        || pathLow.endsWith(".m3u8")
                        || pathLow.endsWith(".m3u")
                        || urlLow.contains(".m3u8");
                boolean looksMedia = ctLow.startsWith("video/") || ctLow.startsWith("audio/");

                if (looksMedia && !looksHls) {
                    return ChannelStatus.OK;
                }

                in = c.getInputStream();
                byte[] buf = new byte[1024];
                int total = 0;
                while (total < buf.length) {
                    int n = in.read(buf, total, buf.length - total);
                    if (n < 0) break;
                    total += n;
                    String head = new String(buf, 0, total, "UTF-8");
                    if (head.contains("#EXTM3U")) {
                        return ChannelStatus.OK;
                    }
                }
                if (total <= 0) return ChannelStatus.UNKNOWN;  // couldn't read body -> don't condemn
                String head = new String(buf, 0, total, "UTF-8");
                return head.contains("#EXTM3U") ? ChannelStatus.OK : ChannelStatus.BAD;
            }
            return ChannelStatus.UNKNOWN;
        } catch (java.net.UnknownHostException e) {
            return ChannelStatus.UNKNOWN;                      // flaky DNS on weak link -> retry later
        } catch (Exception e) {
            return ChannelStatus.UNKNOWN;                      // timeout / IO -> retry later
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
            if (c != null) c.disconnect();
        }
    }

    private static boolean isGeoBlockedUrl(String url) {
        if (url == null) return false;
        String low = url.toLowerCase(Locale.US);
        return low.contains("rtk_block") || low.contains("geoblock");
    }

    private Reachability() {}
}
