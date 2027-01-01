package com.faizi.tvchannels;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.StateSet;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    private static final int LIST_ID = 1001;
    private static final long CLOCK_INTERVAL_MS = 30_000L;
    private static final long DIGIT_COMMIT_MS = 2_000L;
    private static boolean autoLaunchedThisSession;
    public static volatile boolean appStarted;

    private final List<Channel> all = new ArrayList<>();
    private final List<Channel> shown = new ArrayList<>();
    private final List<String> categories = new ArrayList<>();

    private ChannelStatus status;
    private ArrayAdapter<Channel> adapter;
    private TextView headerTitle;
    private TextView headerClock;
    private TextView digitBadge;
    private HorizontalScrollView hs;
    private ListView listView;
    private LinearLayout tabsRow;
    private LinearLayout epgBar;
    private TextView epgNow;
    private TextView epgNext;
    private int selectedPos = -1;
    private String current = "Все";
    private ExecutorService probePool;
    private boolean skipNextProbe;
    private long lastExitPressMs;

    private final SimpleDateFormat headerClockFmt =
            new SimpleDateFormat("EEE, d MMM  •  HH:mm", new Locale("ru", "RU"));
    private final Handler clockHandler = new Handler();
    private final Runnable clockTask = new Runnable() {
        @Override
        public void run() {
            updateClock();
            clockHandler.postDelayed(this, CLOCK_INTERVAL_MS);
        }
    };

    private final StringBuilder digitBuf = new StringBuilder(3);
    private final Handler digitHandler = new Handler();
    private final Runnable commitDigits = new Runnable() {
        @Override
        public void run() {
            commitDigitsNow();
        }
    };

    private final Handler epgHandler = new Handler();
    private final Runnable epgUpdatedUi = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()) {
                updateEpgBar();
            }
        }
    };
    private final Runnable reloadChannelsUiRun = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()) {
                reloadChannelsUi();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appStarted = true;
        TlsSetup.install(this);
        status = new ChannelStatus(this);
        EpgManager.loadCache(this);
        EpgManager.addListener(epgUpdatedUi);

        loadChannels();
        buildCategories();
        String lastCat = getSharedPreferences("prefs", MODE_PRIVATE).getString("last_category", null);
        if (lastCat != null && categories.contains(lastCat)) {
            current = lastCat;
        } else if (categories.contains("Федеральные")) {
            current = "Федеральные";
        } else {
            current = "Все";
        }

        FrameLayout frameRoot = new FrameLayout(this);
        frameRoot.setBackgroundColor(0xFF0E0E0E);

        LinearLayout rootV = new LinearLayout(this);
        rootV.setOrientation(LinearLayout.VERTICAL);
        rootV.setBackgroundColor(0xFF0E0E0E);

        // --- Header bar with title, date & clock ---
        LinearLayout headerBar = new LinearLayout(this);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setBackgroundColor(0xFF141923);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setPadding(32, 12, 32, 12);

        headerTitle = new TextView(this);
        headerTitle.setText("Русское ТВ");
        headerTitle.setTextColor(0xFFFFFFFF);
        headerTitle.setTextSize(20);
        headerTitle.setTypeface(null, Typeface.BOLD);
        headerTitle.setSingleLine(true);
        headerTitle.setEllipsize(TextUtils.TruncateAt.END);
        headerBar.addView(headerTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        headerClock = new TextView(this);
        headerClock.setTextColor(0xFFCBD5E1);
        headerClock.setTextSize(17);
        headerClock.setSingleLine(true);
        headerBar.addView(headerClock, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateClock();

        rootV.addView(headerBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View headerDivider = new View(this);
        headerDivider.setBackgroundColor(0xFF263044);
        rootV.addView(headerDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        // --- Tab bar ---
        hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setPadding(8, 10, 8, 10);
        hs.addView(tabsRow);
        rootV.addView(hs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        buildTabs();

        // --- Channel list ---
        listView = new ListView(this);
        listView.setId(LIST_ID);
        listView.setItemsCanFocus(false);
        listView.setNextFocusLeftId(LIST_ID);
        listView.setNextFocusRightId(LIST_ID);
        listView.setNextFocusDownId(LIST_ID);
        listView.setBackgroundColor(0xFF0E0E0E);
        listView.setCacheColorHint(0xFF0E0E0E);
        listView.setDivider(new ColorDrawable(0xFF1C1C1C));
        listView.setDividerHeight(1);
        listView.setSelector(new ColorDrawable(0xFF2B6FFF));
        adapter = new ArrayAdapter<Channel>(this, android.R.layout.simple_list_item_1, shown) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                Channel c = getItem(position);
                tv.setText((position + 1) + ". " + (c != null ? c.name : ""));
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(20);
                tv.setPadding(48, 26, 48, 26);
                return tv;
            }
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int pos, long id) {
                launchPlayer(shown, pos);
            }
        });
        listView.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectedPos = position;
                updateEpgBar(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                selectedPos = -1;
                updateEpgBar(-1);
            }
        });
        listView.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                        || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    return true; // Never jump out of the list into another category tab.
                }
                if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                int pos = listView.getSelectedItemPosition();
                if (pos < 0) pos = selectedPos;
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (!shown.isEmpty() && pos >= shown.size() - 1) {
                        listView.setSelection(0);
                        selectedPos = 0;
                        updateEpgBar(0);
                        return true; // Wrap cleanly to the first row.
                    }
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (pos == 0) {
                        focusActiveTab();
                        return true;
                    } else if (pos < 0 && !shown.isEmpty()) {
                        listView.setSelection(0);
                        selectedPos = 0;
                        updateEpgBar(0);
                        return true;
                    }
                }
                return false;
            }
        });
        rootV.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Fixed 2-line EPG info strip (always VISIBLE to prevent relayout stutter) ---
        epgBar = new LinearLayout(this);
        epgBar.setOrientation(LinearLayout.VERTICAL);
        epgBar.setBackgroundColor(0xFF141923);
        epgBar.setVisibility(View.VISIBLE);
        View epgDivider = new View(this);
        epgDivider.setBackgroundColor(0xFF263044);
        epgBar.addView(epgDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        LinearLayout epgInner = new LinearLayout(this);
        epgInner.setOrientation(LinearLayout.VERTICAL);
        epgInner.setPadding(32, 12, 32, 12);
        epgNow = new TextView(this);
        epgNow.setTextColor(0xFFFFFFFF);
        epgNow.setTextSize(15);
        epgNow.setTypeface(null, Typeface.BOLD);
        epgNow.setSingleLine(true);
        epgNow.setEllipsize(TextUtils.TruncateAt.END);
        epgNext = new TextView(this);
        epgNext.setTextColor(0xFFA8B4C8);
        epgNext.setTextSize(14);
        epgNext.setSingleLine(true);
        epgNext.setEllipsize(TextUtils.TruncateAt.END);
        epgInner.addView(epgNow);
        epgInner.addView(epgNext);
        epgBar.addView(epgInner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootV.addView(epgBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // --- Compact non-focusable colored-dot legend bar ---
        View legendDivider = new View(this);
        legendDivider.setBackgroundColor(0xFF1E2636);
        legendDivider.setFocusable(false);
        rootV.addView(legendDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        TextView legendBar = new TextView(this);
        legendBar.setBackgroundColor(0xFF0D1118);
        legendBar.setPadding(32, 6, 32, 6);
        legendBar.setTextSize(13);
        legendBar.setTextColor(0xFF9AA7BC);
        legendBar.setSingleLine(true);
        legendBar.setEllipsize(TextUtils.TruncateAt.END);
        legendBar.setFocusable(false);
        legendBar.setClickable(false);
        legendBar.setText(buildLegendText());
        rootV.addView(legendBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        frameRoot.addView(rootV, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // --- Floating numeric keypad badge ---
        digitBadge = new TextView(this);
        digitBadge.setTextColor(0xFFFFFFFF);
        digitBadge.setTextSize(34);
        digitBadge.setTypeface(null, Typeface.BOLD);
        digitBadge.setBackgroundColor(0xCC0E121A);
        digitBadge.setPadding(28, 12, 28, 12);
        digitBadge.setVisibility(View.GONE);
        int margin = dp(24);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        badgeLp.setMargins(margin, margin, margin, margin);
        frameRoot.addView(digitBadge, badgeLp);

        setContentView(frameRoot);
        refilter();
        // Start focus on the active category tab so Left/Right switch categories immediately.
        if (tabsRow.getChildCount() > 0) focusActiveTab();

        if (!all.isEmpty()) {
            // Schedule EPG fetch 1.5s after launch; intentionally NOT cancelled in onStop()
            // so initial auto-launch into PlayerActivity does not cancel the first EPG download.
            final List<Channel> allCopy = new ArrayList<>(all);
            epgHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    EpgManager.refreshAsync(getApplicationContext(), allCopy, epgUpdatedUi);
                }
            }, 1500L);
        }
        epgHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                ChannelsUpdater.refreshAsync(getApplicationContext(), false, reloadChannelsUiRun);
            }
        }, 2500L);

        if (savedInstanceState == null && !autoLaunchedThisSession && !all.isEmpty()) {
            autoLaunchedThisSession = true;
            autoLaunchLastChannel();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void updateClock() {
        if (headerClock == null) return;
        String s = headerClockFmt.format(new Date());
        if (s.length() > 0) {
            s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        }
        headerClock.setText(s);
    }

    private void clearDigits() {
        digitHandler.removeCallbacks(commitDigits);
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
        if (num >= 1 && num <= shown.size()) {
            int idx = num - 1;
            selectedPos = idx;
            if (listView != null) listView.setSelection(idx);
            updateEpgBar(idx);
            launchPlayer(shown, idx);
        } else {
            Toast.makeText(this, "Нет канала №" + num, Toast.LENGTH_SHORT).show();
        }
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
            digitHandler.removeCallbacks(commitDigits);
            digitHandler.postDelayed(commitDigits, DIGIT_COMMIT_MS);
            return true;
        }
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                && digitBuf.length() > 0) {
            digitHandler.removeCallbacks(commitDigits);
            commitDigitsNow();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MENU
                || keyCode == KeyEvent.KEYCODE_INFO
                || keyCode == KeyEvent.KEYCODE_PROG_BLUE
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH) {
            showAppsDialog();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_PROG_RED) {
            openOriginalHomeLauncher();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_PROG_GREEN) {
            openSystemSettings();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_PROG_YELLOW) {
            restoreHiddenChannels();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            handleExitPress();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        handleExitPress();
    }

    private void handleExitPress() {
        long now = System.currentTimeMillis();
        if (now - lastExitPressMs < 2500L) {
            lastExitPressMs = 0L;
            launchFirstOtherHomeSilently();
            finish();
        } else {
            lastExitPressMs = now;
            Toast.makeText(this, "Нажмите EXIT ещё раз для выхода", Toast.LENGTH_SHORT).show();
        }
    }

    private void launchFirstOtherHomeSilently() {
        try {
            PackageManager pm = getPackageManager();
            String selfPkg = getPackageName();
            Intent homeQuery = new Intent(Intent.ACTION_MAIN);
            homeQuery.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> homeAll = pm.queryIntentActivities(homeQuery, 0);
            if (homeAll != null) {
                for (ResolveInfo ri : homeAll) {
                    if (ri.activityInfo != null && !selfPkg.equals(ri.activityInfo.packageName)) {
                        Intent launch = new Intent(Intent.ACTION_MAIN);
                        launch.addCategory(Intent.CATEGORY_HOME);
                        launch.setComponent(new ComponentName(
                                ri.activityInfo.packageName, ri.activityInfo.name));
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(launch);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static CharSequence buildLegendText() {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        appendDot(sb, 0xFFEF4444, " Выход в ТВ   ");
        appendDot(sb, 0xFF22C55E, " Настройки   ");
        appendDot(sb, 0xFFEAB308, " Обновить   ");
        appendDot(sb, 0xFF3B82F6, " Приложения   •   2×EXIT — выход");
        return sb;
    }

    private static void appendDot(SpannableStringBuilder sb, int color, String label) {
        int start = sb.length();
        sb.append("●");
        sb.setSpan(new ForegroundColorSpan(color), start, start + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(label);
    }

    private void autoLaunchLastChannel() {
        List<Channel> playable = collectPlayableForCategory(current);
        if (playable.isEmpty() && !"Федеральные".equals(current) && categories.contains("Федеральные")) {
            playable = collectPlayableForCategory("Федеральные");
        }
        if (playable.isEmpty()) {
            playable = collectPlayableForCategory("Все");
        }
        if (playable.isEmpty()) return;

        String lastUrl = getSharedPreferences("prefs", MODE_PRIVATE).getString("last_url", null);
        int targetIndex = 0;
        if (lastUrl != null) {
            for (int i = 0; i < playable.size(); i++) {
                if (lastUrl.equals(playable.get(i).url)) {
                    targetIndex = i;
                    break;
                }
            }
        }

        skipNextProbe = true;
        launchPlayer(playable, targetIndex);
    }

    private List<Channel> collectPlayableForCategory(String cat) {
        List<Channel> out = new ArrayList<>();
        for (Channel c : all) {
            if (!"Все".equals(cat) && !cat.equals(c.category)) continue;
            if (status.get(c.url) != ChannelStatus.BAD) out.add(c);
        }
        return out;
    }

    private void launchPlayer(List<Channel> list, int pos) {
        if (list.isEmpty() || pos < 0 || pos >= list.size()) return;
        getSharedPreferences("prefs", MODE_PRIVATE).edit()
                .putString("last_category", current)
                .apply();
        ArrayList<String> urls = new ArrayList<>(list.size());
        ArrayList<String> names = new ArrayList<>(list.size());
        for (Channel c : list) {
            urls.add(c.url);
            names.add(c.name);
        }
        Channel selected = list.get(pos);
        Intent i = new Intent(MainActivity.this, PlayerActivity.class);
        i.putExtra(PlayerActivity.EXTRA_URL, selected.url);
        i.putExtra(PlayerActivity.EXTRA_NAME, selected.name);
        i.putStringArrayListExtra(PlayerActivity.EXTRA_URLS, urls);
        i.putStringArrayListExtra(PlayerActivity.EXTRA_NAMES, names);
        i.putExtra(PlayerActivity.EXTRA_INDEX, pos);
        startActivity(i);
    }

    @Override
    protected void onStart() {
        super.onStart();
        clockHandler.removeCallbacks(clockTask);
        clockHandler.post(clockTask);
        // Re-check anything still unknown. Runs on return from the player too.
        if (adapter != null) refilter();
        if (skipNextProbe) {
            skipNextProbe = false;
            return;
        }
        if (!all.isEmpty() && EpgManager.isEmpty()) {
            EpgManager.refreshAsync(getApplicationContext(), new ArrayList<>(all), epgUpdatedUi);
        }
        AppUpdater.checkAsync(MainActivity.this, false);
        startProbing();
    }

    @Override
    protected void onStop() {
        super.onStop();
        clockHandler.removeCallbacks(clockTask);
        clearDigits();
        // CRITICAL: stop probing while a channel plays, so dozens of background
        // HTTPS requests don't starve the stream of the little bandwidth there is.
        if (probePool != null) {
            probePool.shutdownNow();
            probePool = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Pick up channels that just failed during playback and highlight last watched channel.
        if (adapter != null) {
            refilter();
            syncSelectionToLastUrl();
        }
    }

    private void syncSelectionToLastUrl() {
        if (listView == null || shown.isEmpty()) return;
        String lastUrl = getSharedPreferences("prefs", MODE_PRIVATE).getString("last_url", null);
        if (lastUrl == null) return;
        for (int i = 0; i < shown.size(); i++) {
            if (lastUrl.equals(shown.get(i).url)) {
                selectedPos = i;
                listView.setSelection(i);
                listView.requestFocus();
                updateEpgBar(i);
                return;
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        clockHandler.removeCallbacksAndMessages(null);
        clearDigits();
        EpgManager.removeListener(epgUpdatedUi);
        epgHandler.removeCallbacksAndMessages(null);
        if (probePool != null) probePool.shutdownNow();
    }

    // ---- data ----

    private void loadChannels() {
        all.clear();
        boolean loadedRemote = false;
        File remoteFile = ChannelsUpdater.loadRemoteFile(this);
        if (remoteFile != null) {
            try {
                FileInputStream in = new FileInputStream(remoteFile);
                List<Channel> remote = M3uParser.parse(
                        new BufferedReader(new InputStreamReader(in, "UTF-8")));
                in.close();
                if (remote.size() >= 5) {
                    all.addAll(remote);
                    loadedRemote = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (!loadedRemote) {
            try {
                InputStream in = getAssets().open("channels.m3u");
                all.addAll(M3uParser.parse(new BufferedReader(new InputStreamReader(in, "UTF-8"))));
                in.close();
            } catch (Exception ignored) {
            }
        }
        File ext = Environment.getExternalStorageDirectory();
        for (String f : new String[]{"russia.m3u", "tv.m3u", "channels.m3u"}) {
            File file = new File(ext, f);
            if (file.exists()) {
                try {
                    FileInputStream in = new FileInputStream(file);
                    all.addAll(M3uParser.parse(new BufferedReader(new InputStreamReader(in, "UTF-8"))));
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void reloadChannelsUi() {
        loadChannels();
        buildCategories();
        if (!categories.contains(current)) {
            current = categories.contains("Федеральные") ? "Федеральные" : "Все";
        }
        buildTabs();
        selectedPos = -1;
        refilter();
        if (!all.isEmpty()) {
            EpgManager.refreshAsync(getApplicationContext(), new ArrayList<>(all), epgUpdatedUi);
        }
        Toast.makeText(this, "Плейлист обновлён (" + all.size() + " кан.)", Toast.LENGTH_SHORT).show();
    }

    private void buildCategories() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (Channel c : all) set.add(c.category);
        set.remove("Все");
        boolean hasFederal = set.remove("Федеральные");
        List<String> sorted = new ArrayList<>(set);
        Collator ruCollator = Collator.getInstance(new Locale("ru", "RU"));
        Collections.sort(sorted, ruCollator);
        categories.clear();
        categories.add("Все");
        if (hasFederal) categories.add("Федеральные");
        categories.addAll(sorted);
    }

    // ---- UI ----

    private void buildTabs() {
        tabsRow.removeAllViews();
        for (final String cat : categories) {
            final TextView tab = new TextView(this);
            tab.setText(cat);
            tab.setTextSize(17);
            tab.setPadding(36, 18, 36, 18);
            tab.setFocusable(true);
            tab.setNextFocusDownId(LIST_ID);
            tab.setBackgroundDrawable(tabBackground());
            tab.setSelected(cat.equals(current));
            tab.setTextColor(cat.equals(current) ? 0xFFFFFFFF : 0xFFB0B0B0);
            tab.setTypeface(null, cat.equals(current) ? Typeface.BOLD : Typeface.NORMAL);
            // Switch category as soon as the tab is highlighted with the D-pad.
            tab.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) {
                        selectCategory(cat);
                        scrollToTab(tab);
                    }
                }
            });
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selectCategory(cat);
                    scrollToTab(tab);
                }
            });
            tab.setOnKeyListener(new View.OnKeyListener() {
                @Override
                public boolean onKey(View v, int keyCode, KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN
                            && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (!shown.isEmpty()) {
                            listView.requestFocus();
                            listView.setSelection(0);
                            selectedPos = 0;
                            updateEpgBar(0);
                            return true;
                        }
                    }
                    return false;
                }
            });
            tabsRow.addView(tab);
        }
    }

    private void openOriginalHomeLauncher() {
        try {
            PackageManager pm = getPackageManager();
            String selfPkg = getPackageName();
            Intent homeQuery = new Intent(Intent.ACTION_MAIN);
            homeQuery.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> homeAll = pm.queryIntentActivities(homeQuery, 0);
            if (homeAll != null) {
                for (ResolveInfo ri : homeAll) {
                    if (ri.activityInfo != null && !selfPkg.equals(ri.activityInfo.packageName)) {
                        Intent launch = new Intent(Intent.ACTION_MAIN);
                        launch.addCategory(Intent.CATEGORY_HOME);
                        launch.setComponent(new ComponentName(
                                ri.activityInfo.packageName, ri.activityInfo.name));
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(launch);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        showAppsDialog();
    }

    private void openSystemSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть настройки", Toast.LENGTH_SHORT).show();
        }
    }

    private void restoreHiddenChannels() {
        status.clearBad();
        refilter();
        startProbing();
        ChannelsUpdater.refreshAsync(getApplicationContext(), true, reloadChannelsUiRun);
        if (!all.isEmpty()) {
            EpgManager.forceRefreshAsync(getApplicationContext(), new ArrayList<>(all), epgUpdatedUi);
        }
        Toast.makeText(this, "Каналы и телепрограмма обновляются…", Toast.LENGTH_SHORT).show();
    }

    private void showAppsDialog() {
        PackageManager pm = getPackageManager();
        String selfPkg = getPackageName();
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();

        try {
            // 1. Original TV Home launcher(s)
            Intent homeQuery = new Intent(Intent.ACTION_MAIN);
            homeQuery.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> homeAll = pm.queryIntentActivities(homeQuery, 0);
            List<ResolveInfo> otherHomes = new ArrayList<>();
            if (homeAll != null) {
                for (ResolveInfo ri : homeAll) {
                    if (ri.activityInfo != null && !selfPkg.equals(ri.activityInfo.packageName)) {
                        otherHomes.add(ri);
                    }
                }
            }
            for (ResolveInfo ri : otherHomes) {
                CharSequence lbl = ri.loadLabel(pm);
                String name = (lbl != null && lbl.length() > 0) ? lbl.toString() : ri.activityInfo.packageName;
                labels.add(otherHomes.size() > 1 ? "🏠 Выход в ТВ (" + name + ")" : "🏠 Выход в ТВ");
                final Intent launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_HOME);
                launch.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                actions.add(new Runnable() {
                    @Override public void run() { launchSafely(launch); }
                });
            }
        } catch (Exception ignored) {
        }

        // 2. Android Settings
        labels.add("⚙ Настройки Android");
        actions.add(new Runnable() {
            @Override public void run() { openSystemSettings(); }
        });

        // 3. Restore hidden channels & refresh playlist/EPG
        labels.add("🔄 Обновить список каналов");
        actions.add(new Runnable() {
            @Override public void run() { restoreHiddenChannels(); }
        });

        // 4. Check APK updates from GitHub Releases
        labels.add("⬇ Проверить обновления");
        actions.add(new Runnable() {
            @Override public void run() { AppUpdater.checkAsync(MainActivity.this, true); }
        });

        // 4. Installed launcher apps (deduplicated by package, sorted ru-RU)
        try {
            Intent appQuery = new Intent(Intent.ACTION_MAIN);
            appQuery.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> appAll = pm.queryIntentActivities(appQuery, 0);
            Set<String> seenPkgs = new HashSet<>();
            final List<String[]> entries = new ArrayList<>();
            if (appAll != null) {
                for (ResolveInfo ri : appAll) {
                    if (ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (selfPkg.equals(pkg) || !seenPkgs.add(pkg)) continue;
                    CharSequence lbl = ri.loadLabel(pm);
                    String name = (lbl != null && lbl.length() > 0) ? lbl.toString() : pkg;
                    entries.add(new String[]{name, pkg, ri.activityInfo.name});
                }
            }
            final Collator ruCollator = Collator.getInstance(new Locale("ru", "RU"));
            Collections.sort(entries, new Comparator<String[]>() {
                @Override
                public int compare(String[] a, String[] b) {
                    return ruCollator.compare(a[0], b[0]);
                }
            });
            for (String[] e : entries) {
                Intent launch = pm.getLaunchIntentForPackage(e[1]);
                if (launch == null) {
                    launch = new Intent(Intent.ACTION_MAIN);
                    launch.addCategory(Intent.CATEGORY_LAUNCHER);
                    launch.setComponent(new ComponentName(e[1], e[2]));
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                final Intent appIntent = launch;
                labels.add(e[0]);
                actions.add(new Runnable() {
                    @Override public void run() { launchSafely(appIntent); }
                });
            }
        } catch (Exception ignored) {
        }

        new AlertDialog.Builder(this)
                .setTitle("Приложения ТВ")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        actions.get(which).run();
                    }
                })
                .show();
    }

    private void launchSafely(Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть приложение", Toast.LENGTH_SHORT).show();
        }
    }

    private void scrollToTab(final View tab) {
        if (hs == null || tab == null) return;
        hs.post(new Runnable() {
            @Override
            public void run() {
                int x = tab.getLeft() - (hs.getWidth() - tab.getWidth()) / 2;
                if (x < 0) x = 0;
                hs.smoothScrollTo(x, 0);
            }
        });
    }

    private void focusActiveTab() {
        if (tabsRow == null) return;
        for (int i = 0; i < tabsRow.getChildCount(); i++) {
            View child = tabsRow.getChildAt(i);
            if (child instanceof TextView
                    && current.equals(((TextView) child).getText().toString())) {
                scrollToTab(child);
                child.requestFocus();
                return;
            }
        }
    }

    private void selectCategory(String cat) {
        boolean changed = !cat.equals(current);
        current = cat;
        for (int i = 0; i < tabsRow.getChildCount(); i++) {
            View child = tabsRow.getChildAt(i);
            TextView t = (TextView) child;
            boolean sel = t.getText().toString().equals(current);
            t.setSelected(sel);
            t.setTextColor(sel ? 0xFFFFFFFF : 0xFFB0B0B0);
            t.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
        if (changed) {
            selectedPos = -1;
            refilter();
        }
    }

    /** focused = bright blue, selected = dark blue, otherwise transparent. */
    private StateListDrawable tabBackground() {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, new ColorDrawable(0xFF2B6FFF));
        d.addState(new int[]{android.R.attr.state_selected}, new ColorDrawable(0xFF14346A));
        d.addState(StateSet.WILD_CARD, new ColorDrawable(0x00000000));
        return d;
    }

    private void refilter() {
        shown.clear();
        for (Channel c : all) {
            if (!current.equals("Все") && !c.category.equals(current)) continue;
            if (status.get(c.url) == ChannelStatus.BAD) continue;   // hide known-dead
            shown.add(c);
        }
        adapter.notifyDataSetChanged();
        int pos = (selectedPos >= 0 && selectedPos < shown.size()) ? selectedPos
                : (listView != null && listView.getSelectedItemPosition() >= 0
                        && listView.getSelectedItemPosition() < shown.size()
                        ? listView.getSelectedItemPosition()
                        : (!shown.isEmpty() ? 0 : -1));
        updateEpgBar(pos);
    }

    private void updateEpgBar() {
        int pos = selectedPos;
        if ((pos < 0 || pos >= shown.size()) && listView != null) {
            pos = listView.getSelectedItemPosition();
        }
        if (pos < 0 && !shown.isEmpty()) pos = 0;
        updateEpgBar(pos);
    }

    private void updateEpgBar(int pos) {
        if (epgBar == null) return;
        epgNow.setVisibility(View.VISIBLE);
        epgNext.setVisibility(View.VISIBLE);
        if (pos < 0 || pos >= shown.size()) {
            epgNow.setTextColor(0xFFB8C4D8);
            epgNow.setText("");
            epgNext.setTextColor(0xFF6B778D);
            epgNext.setText("");
            return;
        }
        Channel c = shown.get(pos);
        EpgManager.NowNext nn = EpgManager.getNowNext(c.name);
        if (nn == null) {
            epgNow.setTextColor(0xFFB8C4D8);
            epgNow.setText(c.name + "  •  " + c.category);
            epgNext.setTextColor(0xFF6B778D);
            epgNext.setText(EpgManager.isLoading()
                    ? "Загрузка телепрограммы…" : "Телепрограмма недоступна");
            return;
        }
        if (nn.now != null) {
            epgNow.setTextColor(0xFFFFFFFF);
            epgNow.setText("Сейчас: " + EpgManager.formatTime(nn.now.startMs)
                    + "–" + EpgManager.formatTime(nn.now.stopMs) + "  " + nn.now.title);
        } else {
            epgNow.setTextColor(0xFFB8C4D8);
            epgNow.setText(c.name + "  •  " + c.category);
        }
        if (nn.next != null) {
            epgNext.setTextColor(0xFFA8B4C8);
            epgNext.setText("Далее: " + EpgManager.formatTime(nn.next.startMs)
                    + "  " + nn.next.title);
        } else {
            epgNext.setTextColor(0xFF6B778D);
            epgNext.setText("Телепрограмма недоступна");
        }
    }

    // ---- background liveness probe ----

    private void setHeaderStatus(String text) {
        if (headerTitle != null) headerTitle.setText(text);
    }

    private void startProbing() {
        if (probePool != null && !probePool.isShutdown()) return;   // already running

        final List<Channel> todo = new ArrayList<>();
        for (Channel c : all) {
            if (status.get(c.url) == ChannelStatus.UNKNOWN) todo.add(c);
        }
        if (todo.isEmpty()) {
            setHeaderStatus("Русское ТВ");
            return;
        }

        final AtomicInteger remaining = new AtomicInteger(todo.size());
        setHeaderStatus("Русское ТВ  •  проверка " + remaining.get() + "…");
        // Only 2 threads: gentle on a weak link and on 512 MB of RAM.
        probePool = Executors.newFixedThreadPool(2);
        for (final Channel c : todo) {
            probePool.submit(new Runnable() {
                @Override public void run() {
                    final int st = Reachability.check(c.url);   // OK / BAD / UNKNOWN
                    if (st != ChannelStatus.UNKNOWN) status.set(c.url, st);
                    final int left = remaining.decrementAndGet();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (st == ChannelStatus.BAD
                                    && ("Все".equals(current) || current.equals(c.category))) {
                                int keepPos = selectedPos;
                                if (keepPos < 0 && listView != null) {
                                    keepPos = listView.getSelectedItemPosition();
                                }
                                String keepUrl = (keepPos >= 0 && keepPos < shown.size())
                                        ? shown.get(keepPos).url : null;
                                refilter();   // drop only the truly dead in the active category
                                if (keepUrl != null && !shown.isEmpty()) {
                                    int newPos = -1;
                                    for (int i = 0; i < shown.size(); i++) {
                                        if (keepUrl.equals(shown.get(i).url)) {
                                            newPos = i;
                                            break;
                                        }
                                    }
                                    if (newPos < 0) newPos = Math.min(keepPos, shown.size() - 1);
                                    selectedPos = newPos;
                                    if (listView != null) listView.setSelection(newPos);
                                    updateEpgBar(newPos);
                                }
                            }
                            setHeaderStatus(left > 0 ? "Русское ТВ  •  проверка " + left + "…" : "Русское ТВ");
                        }
                    });
                }
            });
        }
    }
}
