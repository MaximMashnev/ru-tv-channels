package com.faizi.tvchannels;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

import java.util.ArrayList;

@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_URLS = "urls";
    public static final String EXTRA_NAMES = "names";
    public static final String EXTRA_INDEX = "index";

    // Masquerade as a desktop browser so UA-filtered CDNs serve us.
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36";

    private static final int MAX_INITIAL_RETRIES = 2;   // 3 attempts total before first READY
    private static final int MAX_RECOVERY_RETRIES = 5;  // 6 attempts total if stream already played
    private static final long[] RECOVERY_BACKOFF_MS = {500L, 1000L, 2000L, 3000L, 4000L};
    private static final long RENDER_WATCHDOG_MS = 15_000L;
    private static final long SWITCH_DEBOUNCE_MS = 250L;
    private static final long INFO_OVERLAY_MS = 4_500L;
    private static final long DIGIT_COMMIT_MS = 2_000L;

    private ExoPlayer player;
    private TextView status;
    private TextView digitBadge;
    private LinearLayout infoBar;
    private TextView infoTitle;
    private TextView infoClock;
    private TextView infoNow;
    private TextView infoNext;
    private ChannelStatus statusStore;
    private DefaultHttpDataSource.Factory httpFactory;
    private DefaultTrackSelector trackSelector;

    private ArrayList<String> urls = new ArrayList<>();
    private ArrayList<String> names = new ArrayList<>();
    private int currentIndex;
    private int prevIndex = -1;
    private String url;
    private String name;

    private final StringBuilder digitBuf = new StringBuilder(3);
    private final Handler handler = new Handler();
    private boolean everReady;          // stream actually reached STATE_READY at least once
    private boolean firstFrameRendered; // at least one video frame rendered on screen
    private boolean done;               // we've decided to give up and leave
    private boolean audioWarned;        // showed missing/unsupported audio toast for this channel
    private boolean lowFallbackTried;   // already tried forcing Low quality after render stall
    private boolean wasStopped;         // returned from TV standby / background
    private Tracks lastTracks;
    private int retries;
    private int behindLiveCount;

    private final Runnable epgListener = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()
                    && infoBar != null && infoBar.getVisibility() == View.VISIBLE) {
                populateInfoBar();
            }
        }
    };

    private final Runnable hideInfoBar = new Runnable() {
        @Override
        public void run() {
            if (infoBar != null) infoBar.setVisibility(View.GONE);
        }
    };

    private final Runnable commitDigits = new Runnable() {
        @Override
        public void run() {
            commitDigitsNow();
        }
    };

    private final Runnable loadPendingChannel = new Runnable() {
        @Override
        public void run() {
            if (done || player == null || url == null) return;
            if (trackSelector != null) {
                Quality.apply(trackSelector, Quality.get(PlayerActivity.this));
            }
            player.stop();
            player.setMediaSource(createMediaSource(url));
            player.prepare();
            player.setPlayWhenReady(true);
        }
    };

    private final Runnable reconnectTask = new Runnable() {
        @Override
        public void run() {
            reconnectFresh();
        }
    };

    private final Runnable renderWatchdog = new Runnable() {
        @Override
        public void run() {
            if (done || player == null || firstFrameRendered
                    || player.getPlaybackState() == Player.STATE_READY) {
                return;
            }
            int currentQ = Quality.get(PlayerActivity.this);
            if (!lowFallbackTried && currentQ > 0) {
                lowFallbackTried = true;
                if (trackSelector != null) Quality.apply(trackSelector, 0);
                status.setVisibility(View.VISIBLE);
                status.setText("Загрузка...");
                reconnectFresh();
                scheduleRenderWatchdog();
                return;
            }
            int maxRetries = everReady ? MAX_RECOVERY_RETRIES : MAX_INITIAL_RETRIES;
            if (retries < maxRetries) {
                retries++;
                status.setVisibility(View.VISIBLE);
                status.setText("Загрузка… (попытка " + (retries + 1) + "/" + (maxRetries + 1) + ")");
                reconnectFresh();
                scheduleRenderWatchdog();
            } else {
                giveUp("Канал временно недоступен", false);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MainActivity.appStarted = true;
        TlsSetup.install(this);
        EpgManager.loadCache(this);
        EpgManager.addListener(epgListener);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        statusStore = new ChannelStatus(this);
        initPlaylistFromIntent();
        if (urls.isEmpty()) {
            finish();
            return;
        }
        url = urls.get(currentIndex);
        name = names.get(currentIndex);
        saveLastChannel();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        status.setText("Загрузка " + (name != null ? name : "") + "...\n"
                + "(MENU — качество: " + Quality.NAMES[Quality.get(this)] + ")");
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // Translucent bottom channel & EPG overlay (shown briefly on start/switch/quality/OK).
        infoBar = new LinearLayout(this);
        infoBar.setOrientation(LinearLayout.VERTICAL);
        infoBar.setBackgroundColor(0xCC0E121A);
        infoBar.setPadding(36, 18, 36, 18);
        infoBar.setVisibility(View.GONE);

        LinearLayout infoTopRow = new LinearLayout(this);
        infoTopRow.setOrientation(LinearLayout.HORIZONTAL);
        infoTopRow.setGravity(Gravity.CENTER_VERTICAL);

        infoTitle = new TextView(this);
        infoTitle.setTextColor(0xFFFFFFFF);
        infoTitle.setTextSize(19);
        infoTitle.setTypeface(null, Typeface.BOLD);
        infoTitle.setSingleLine(true);
        infoTitle.setEllipsize(TextUtils.TruncateAt.END);
        infoTopRow.addView(infoTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        infoClock = new TextView(this);
        infoClock.setTextColor(0xFFCBD5E1);
        infoClock.setTextSize(17);
        infoClock.setSingleLine(true);
        infoClock.setPadding(24, 0, 0, 0);
        infoTopRow.addView(infoClock, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        infoNow = new TextView(this);
        infoNow.setTextColor(0xFFE6ECF5);
        infoNow.setTextSize(15);
        infoNow.setSingleLine(true);
        infoNow.setEllipsize(TextUtils.TruncateAt.END);

        infoNext = new TextView(this);
        infoNext.setTextColor(0xFFA8B4C8);
        infoNext.setTextSize(14);
        infoNext.setSingleLine(true);
        infoNext.setEllipsize(TextUtils.TruncateAt.END);

        infoBar.addView(infoTopRow);
        infoBar.addView(infoNow);
        infoBar.addView(infoNext);
        root.addView(infoBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        // Floating top-right numeric keypad badge.
        digitBadge = new TextView(this);
        digitBadge.setTextColor(0xFFFFFFFF);
        digitBadge.setTextSize(34);
        digitBadge.setTypeface(null, Typeface.BOLD);
        digitBadge.setBackgroundColor(0xCC0E121A);
        digitBadge.setPadding(28, 12, 28, 12);
        digitBadge.setVisibility(View.GONE);
        int margin = Math.round(24 * getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        badgeLp.setMargins(margin, margin, margin, margin);
        root.addView(digitBadge, badgeLp);

        setContentView(root);
        showInfoBar();

        httpFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent(BROWSER_UA)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(20000)
                .setReadTimeoutMs(20000);

        trackSelector = new DefaultTrackSelector(this);
        Quality.apply(trackSelector, Quality.get(this));

        // Memory-safe KitKat load control: hard 12 MB cap prevents Dalvik OOM in HD.
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        10_000,  // min buffer
                        20_000,  // max buffer
                        1_500,   // buffer before playback starts
                        2_500)   // buffer required after a rebuffer
                .setTargetBufferBytes(12 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();

        player = new ExoPlayer.Builder(this)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setBandwidthMeter(new DefaultBandwidthMeter.Builder(this)
                        .setInitialBitrateEstimate(8_000_000L)
                        .build())
                .setAudioAttributes(audioAttributes, true)
                .build();
        player.setVideoSurfaceView(surface);

        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) {
                    everReady = true;
                    firstFrameRendered = true;
                    retries = 0;                               // recovered cleanly
                    behindLiveCount = 0;
                    cancelRenderWatchdog();
                    status.setVisibility(View.GONE);
                    if (url != null) statusStore.setOk(url);   // confirmed playable
                    checkAudioSupport(lastTracks);
                } else if (state == Player.STATE_BUFFERING) {
                    status.setVisibility(View.VISIBLE);
                    status.setText("Загрузка...");
                    if (!firstFrameRendered) {
                        scheduleRenderWatchdog();
                    }
                } else if (state == Player.STATE_ENDED) {
                    if (!done && player != null) {
                        status.setVisibility(View.VISIBLE);
                        status.setText("Загрузка...");
                        handler.removeCallbacks(reconnectTask);
                        handler.postDelayed(reconnectTask, 300L);
                    }
                }
            }

            @Override
            public void onRenderedFirstFrame() {
                firstFrameRendered = true;
                retries = 0;
                cancelRenderWatchdog();
                status.setVisibility(View.GONE);
                checkAudioSupport(lastTracks);
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (videoSize != null && videoSize.width > 0) {
                    firstFrameRendered = true;
                    cancelRenderWatchdog();
                    status.setVisibility(View.GONE);
                    checkAudioSupport(lastTracks);
                }
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                lastTracks = tracks;
                checkAudioSupport(tracks);
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                handlePlayerError(error);
            }
        });

        player.setMediaSource(createMediaSource(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void initPlaylistFromIntent() {
        ArrayList<String> extraUrls = getIntent().getStringArrayListExtra(EXTRA_URLS);
        ArrayList<String> extraNames = getIntent().getStringArrayListExtra(EXTRA_NAMES);
        if (extraUrls != null && !extraUrls.isEmpty()) {
            urls = new ArrayList<>(extraUrls);
            names = new ArrayList<>();
            for (int i = 0; i < urls.size(); i++) {
                String n = (extraNames != null && i < extraNames.size()) ? extraNames.get(i) : "";
                names.add(n != null ? n : "");
            }
            currentIndex = getIntent().getIntExtra(EXTRA_INDEX, 0);
            if (currentIndex < 0) currentIndex = 0;
            if (currentIndex >= urls.size()) currentIndex = urls.size() - 1;
        } else {
            String singleUrl = getIntent().getStringExtra(EXTRA_URL);
            String singleName = getIntent().getStringExtra(EXTRA_NAME);
            if (singleUrl != null && singleUrl.length() > 0) {
                urls.add(singleUrl);
                names.add(singleName != null ? singleName : "");
                currentIndex = 0;
            }
        }
    }

    private HlsMediaSource createMediaSource(String streamUrl) {
        // Retry transient segment/load errors several times before surfacing a fatal error.
        return new HlsMediaSource.Factory(httpFactory)
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(6))
                .createMediaSource(MediaItem.fromUri(streamUrl));
    }

    private void saveLastChannel() {
        if (url == null) return;
        SharedPreferences prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        prefs.edit()
                .putString("last_url", url)
                .putString("last_name", name != null ? name : "")
                .apply();
    }

    private void switchChannel(int delta) {
        if (urls.isEmpty() || player == null) return;
        int target = (currentIndex + delta + urls.size()) % urls.size();
        jumpToChannel(target);
    }

    private void jumpToChannel(int targetIndex) {
        if (urls.isEmpty() || player == null) return;
        if (targetIndex < 0 || targetIndex >= urls.size()) return;
        if (targetIndex != currentIndex) {
            prevIndex = currentIndex;
        }
        handler.removeCallbacksAndMessages(null);
        digitBuf.setLength(0);
        if (digitBadge != null) digitBadge.setVisibility(View.GONE);
        currentIndex = targetIndex;
        url = urls.get(currentIndex);
        name = names.get(currentIndex);
        everReady = false;
        firstFrameRendered = false;
        done = false;
        audioWarned = false;
        lowFallbackTried = false;
        lastTracks = null;
        retries = 0;
        behindLiveCount = 0;
        saveLastChannel();

        status.setVisibility(View.VISIBLE);
        status.setText("Загрузка " + (name != null ? name : "") + "...");
        showInfoBar();
        handler.postDelayed(loadPendingChannel, SWITCH_DEBOUNCE_MS);
    }

    private void clearDigits() {
        handler.removeCallbacks(commitDigits);
        digitBuf.setLength(0);
        if (digitBadge != null) digitBadge.setVisibility(View.GONE);
    }

    private static int digitFromKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    private void commitDigitsNow() {
        if (digitBuf.length() == 0) return;
        String raw = digitBuf.toString();
        clearDigits();
        int num;
        try {
            num = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return;
        }
        if (num >= 1 && num <= urls.size()) {
            jumpToChannel(num - 1);
        } else {
            Toast.makeText(this, "Нет канала №" + num, Toast.LENGTH_SHORT).show();
        }
    }

    private void populateInfoBar() {
        if (infoBar == null) return;
        infoTitle.setText((currentIndex + 1) + ". " + (name != null ? name : "")
                + "   •   " + Quality.NAMES[Quality.get(this)]);
        if (infoClock != null) {
            infoClock.setText(EpgManager.formatTime(System.currentTimeMillis()));
        }
        EpgManager.NowNext nn = EpgManager.getNowNext(name);
        if (nn != null && nn.now != null) {
            infoNow.setText("Сейчас: " + EpgManager.formatTime(nn.now.startMs)
                    + "–" + EpgManager.formatTime(nn.now.stopMs) + "  " + nn.now.title);
            infoNow.setVisibility(View.VISIBLE);
        } else {
            infoNow.setVisibility(View.GONE);
        }
        if (nn != null && nn.next != null) {
            infoNext.setText("Далее: " + EpgManager.formatTime(nn.next.startMs)
                    + "  " + nn.next.title);
            infoNext.setVisibility(View.VISIBLE);
        } else {
            infoNext.setVisibility(View.GONE);
        }
    }

    private void showInfoBar() {
        if (infoBar == null) return;
        populateInfoBar();
        infoBar.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfoBar);
        handler.postDelayed(hideInfoBar, INFO_OVERLAY_MS);
    }

    private void reconnectFresh() {
        if (done || player == null || url == null) return;
        player.stop();
        player.setMediaSource(createMediaSource(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void scheduleRenderWatchdog() {
        handler.removeCallbacks(renderWatchdog);
        handler.postDelayed(renderWatchdog, RENDER_WATCHDOG_MS);
    }

    private void cancelRenderWatchdog() {
        handler.removeCallbacks(renderWatchdog);
    }

    private void checkAudioSupport(Tracks tracks) {
        if (done || audioWarned || !firstFrameRendered || tracks == null) return;
        boolean hasSupportedAudio = false;
        boolean hasSelectedAudio = false;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() == C.TRACK_TYPE_AUDIO) {
                if (group.isSupported()) hasSupportedAudio = true;
                if (group.isSelected()) hasSelectedAudio = true;
            }
        }
        if (!hasSupportedAudio || !hasSelectedAudio) {
            audioWarned = true;
            Toast.makeText(this, "В этом потоке нет поддерживаемого звука", Toast.LENGTH_LONG).show();
        }
    }

    /**
     * A playback error here does NOT mean the channel is dead. On a weak/variable
     * link the buffer drains and ExoPlayer raises a transient load error — that is a
     * bandwidth problem, not a broken stream. So we:
     *   - retry (re-prepare) several times with a short backoff,
     *   - only mark a channel BAD (auto-hide) when it's DEFINITIVELY unplayable
     *     (bad HTTP status / not found / unsupported) AND it never started,
     *   - never hide a channel that already played, or one that only timed out.
     */
    private void handlePlayerError(PlaybackException error) {
        if (done || player == null) return;
        cancelRenderWatchdog();
        int code = error.errorCode;
        Log.e("RuTV", "player error " + error.getErrorCodeName() + " (" + code + ")", error);

        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && behindLiveCount < 5) {
            behindLiveCount++;
            status.setVisibility(View.VISIBLE);
            status.setText("Загрузка...");
            handler.removeCallbacks(reconnectTask);
            handler.postDelayed(reconnectTask, 300L);
            return;
        }

        Throwable cause = error.getCause();
        boolean isHttp5xx = code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                && cause instanceof HttpDataSource.InvalidResponseCodeException
                && ((HttpDataSource.InvalidResponseCodeException) cause).responseCode >= 500;

        boolean definitive = !isHttp5xx && (
                code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
             || code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
             || code == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
             || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
             || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
             || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
             || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
             || code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
             || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED);

        // Genuinely unplayable and never got going -> hide it from the list.
        if (definitive && !everReady) {
            giveUp("Канал временно недоступен", true);
            return;
        }

        // Otherwise it's transient / bandwidth -> rebuild fresh HLS source and retry.
        int maxRetries = everReady ? MAX_RECOVERY_RETRIES : MAX_INITIAL_RETRIES;
        if (retries < maxRetries) {
            long delayMs = everReady
                    ? RECOVERY_BACKOFF_MS[Math.min(retries, RECOVERY_BACKOFF_MS.length - 1)]
                    : 1500L;
            retries++;
            status.setVisibility(View.VISIBLE);
            status.setText("Загрузка… (попытка " + (retries + 1) + "/" + (maxRetries + 1) + ")");
            handler.removeCallbacks(reconnectTask);
            handler.postDelayed(reconnectTask, delayMs);
            return;
        }

        // Out of retries. If it played before, it's a weak link — keep it in the list.
        giveUp("Канал временно недоступен", false);
    }

    private void giveUp(String msg, boolean hide) {
        done = true;
        cancelRenderWatchdog();
        handler.removeCallbacks(reconnectTask);
        if (hide && url != null) statusStore.setBad(url);
        status.setVisibility(View.VISIBLE);
        status.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        handler.postDelayed(new Runnable() {
            @Override public void run() { finish(); }
        }, 3000);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int d = digitFromKey(keyCode);
        if (d >= 0) {
            if (digitBuf.length() < 3) {
                digitBuf.append(d);
            }
            if (digitBadge != null) {
                digitBadge.setText(digitBuf.toString());
                digitBadge.setVisibility(View.VISIBLE);
            }
            handler.removeCallbacks(commitDigits);
            handler.postDelayed(commitDigits, DIGIT_COMMIT_MS);
            return true;
        }
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                && digitBuf.length() > 0) {
            handler.removeCallbacks(commitDigits);
            commitDigitsNow();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_LAST_CHANNEL) {
            if (prevIndex >= 0 && prevIndex < urls.size() && prevIndex != currentIndex) {
                jumpToChannel(prevIndex);
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_GUIDE
                || keyCode == KeyEvent.KEYCODE_BOOKMARK
                || keyCode == KeyEvent.KEYCODE_TV_CONTENTS_MENU
                || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finish();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            switchChannel(-1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_CHANNEL_UP
                || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            switchChannel(1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            int q = Quality.cycle(this);
            if (trackSelector != null) Quality.apply(trackSelector, q);
            showInfoBar();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_INFO
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER) {
            showInfoBar();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            return true; // Avoid accidental quality changes on the D-pad circle.
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (done) {
            finish();
            return;
        }
        if (wasStopped && player != null) {
            wasStopped = false;
            firstFrameRendered = false;
            retries = 0;
            behindLiveCount = 0;
            status.setVisibility(View.VISIBLE);
            status.setText("Загрузка " + (name != null ? name : "") + "...");
            showInfoBar();
            reconnectFresh();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        wasStopped = true;
        clearDigits();
        handler.removeCallbacksAndMessages(null);
        if (player != null) player.setPlayWhenReady(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        EpgManager.removeListener(epgListener);
        handler.removeCallbacksAndMessages(null);   // cancel pending retry/finish/watchdog
        if (player != null) {
            player.release();
            player = null;
        }
    }
}
