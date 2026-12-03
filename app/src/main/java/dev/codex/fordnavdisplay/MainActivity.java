package dev.codex.fordnavdisplay;

import android.app.Activity;
import android.app.Dialog;
import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Build;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    // Catppuccin Mocha.
    private static final int BASE = Color.rgb(30, 30, 46);
    private static final int MANTLE = Color.rgb(24, 24, 37);
    private static final int CRUST = Color.rgb(17, 17, 27);
    private static final int SURFACE0 = Color.rgb(49, 50, 68);
    private static final int SURFACE1 = Color.rgb(69, 71, 90);
    private static final int OVERLAY0 = Color.rgb(108, 112, 134);
    private static final int TEXT = Color.rgb(205, 214, 244);
    private static final int SUBTEXT = Color.rgb(166, 173, 200);
    private static final int MAUVE = Color.rgb(203, 166, 247);
    private static final int PEACH = Color.rgb(250, 179, 135);
    private static final int ACCENT = MAUVE;
    private static final int REQUEST_BLUETOOTH_CONNECT = 704;
    private static final int REQUEST_LOCATION_SPEED = 705;
    private static final String[] SOURCE_IDS = {"auto", "vela", "google"};

    private TextView previewTitle, previewRoad, statusLine;
    private TextView syncValue, accessValue, speedValue, sessionValue, mapEventValue;
    private TextView mainSwitchLabel, testToggleValue;
    private Switch mainSwitch;
    private LinearLayout mainSwitchRow, testPanel;
    private RadioButton[] sourceRadios;
    private int lcdInnerWidth;
    private boolean showPage2;
    private boolean pendingEnableAfterBluetoothPermission;
    private boolean pendingEnableAfterLocationPermission;
    private String pendingMapSource;
    private android.content.SharedPreferences observedPrefs;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener liveStatusListener =
            (preferences, key) -> runOnUiThread(this::refresh);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        DiagnosticLog.installUncaughtHandler(this);
        DiagnosticLog.info(this, "app_opened", "main screen created");
        applyTestLaunch(getIntent());
        styleSystemBars();

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BASE);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.systemBars()).top : insets.getSystemWindowInsetTop();
            int bottom = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.systemBars()).bottom : insets.getSystemWindowInsetBottom();
            page.setPadding(0, top, 0, dp(8) + bottom);
            return insets;
        });

        TextView title = text("Ford Nav", 26, TEXT);
        title.setPadding(dp(24), dp(20), dp(24), dp(14));
        page.addView(title, matchWrap());

        buildMainSwitch(page);
        buildPreview(page);
        buildSourceSection(page);
        buildStatusSection(page);
        buildTestSection(page);

        setContentView(scroll);
        refresh();
    }

    private void styleSystemBars() {
        Window window = getWindow();
        window.setStatusBarColor(BASE);
        window.setNavigationBarColor(BASE);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
        window.getDecorView().setSystemUiVisibility(0);
    }

    // Android's "main switch" pattern: one full-width row that turns the feature on or off.
    private void buildMainSwitch(LinearLayout page) {
        mainSwitchRow = new LinearLayout(this);
        mainSwitchRow.setGravity(Gravity.CENTER_VERTICAL);
        mainSwitchRow.setPadding(dp(24), dp(14), dp(20), dp(14));
        mainSwitchRow.setOnClickListener(v -> toggleDisplay());
        mainSwitchLabel = text("Use navigation display", 18, TEXT);
        mainSwitchRow.addView(mainSwitchLabel, new LinearLayout.LayoutParams(0, -2, 1));
        mainSwitch = new Switch(this);
        mainSwitch.setClickable(false);
        mainSwitch.setFocusable(false);
        mainSwitchRow.addView(mainSwitch, wrap());
        LinearLayout.LayoutParams params = matchWrap();
        params.leftMargin = dp(16);
        params.rightMargin = dp(16);
        page.addView(mainSwitchRow, params);
    }

    // Mirrors what the radio shows: two 19-character rows, nothing else.
    private void buildPreview(LinearLayout page) {
        LinearLayout lcd = new LinearLayout(this);
        lcd.setOrientation(LinearLayout.VERTICAL);
        lcd.setPadding(dp(18), dp(16), dp(18), dp(16));
        lcd.setBackground(new RippleDrawable(ColorStateList.valueOf(SURFACE0), rounded(CRUST, dp(6)), null));
        // Tap flips between the radio's two pages, like the radio's own page button.
        lcd.setOnClickListener(v -> {
            showPage2 = !showPage2;
            refresh();
        });
        previewTitle = lcdLine();
        previewRoad = lcdLine();
        lcd.addView(previewTitle, matchWrap());
        LinearLayout.LayoutParams roadParams = matchWrap();
        roadParams.topMargin = dp(6);
        lcd.addView(previewRoad, roadParams);
        LinearLayout.LayoutParams lcdParams = matchWrap();
        lcdParams.setMargins(dp(24), dp(16), dp(24), 0);
        page.addView(lcd, lcdParams);
        // Size the monospace text so exactly 19 cells span the box, like the radio's fixed-width rows.
        lcd.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int inner = (r - l) - lcd.getPaddingLeft() - lcd.getPaddingRight();
            if (inner <= 0 || inner == lcdInnerWidth) return;
            lcdInnerWidth = inner;
            android.graphics.Paint paint = new android.graphics.Paint(previewTitle.getPaint());
            paint.setTextSize(100f);
            float px = 100f * inner / paint.measureText("0000000000000000000") * 0.995f;
            previewTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px);
            previewRoad.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px);
        });

        statusLine = text("", 14, SUBTEXT);
        statusLine.setPadding(dp(24), dp(10), dp(24), 0);
        page.addView(statusLine, matchWrap());
    }

    private TextView lcdLine() {
        TextView line = text(" ", 19, TEXT);
        line.setTypeface(Typeface.MONOSPACE);
        line.setSingleLine(true);
        line.setEllipsize(null);
        line.setHorizontallyScrolling(true);
        return line;
    }

    private void buildSourceSection(LinearLayout page) {
        sectionHeader(page, "Map source");
        String[][] labels = {
                {"Auto (Vela, then Google)", null},
                {"Vela Maps", null},
                {"Google Maps", null}
        };
        sourceRadios = new RadioButton[SOURCE_IDS.length];
        for (int i = 0; i < SOURCE_IDS.length; i++) {
            final String id = SOURCE_IDS[i];
            LinearLayout row = listRow(page, () -> setMapSource(id));
            LinearLayout texts = twoLine(labels[i][0], labels[i][1]);
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
            RadioButton radio = new RadioButton(this);
            radio.setClickable(false);
            radio.setFocusable(false);
            radio.setButtonTintList(new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}}, new int[]{ACCENT, OVERLAY0}));
            row.addView(radio, wrap());
            sourceRadios[i] = radio;
        }
    }

    private void buildStatusSection(LinearLayout page) {
        sectionHeader(page, "Status");
        syncValue = statusRow(page, "SYNC Bluetooth", null);
        accessValue = statusRow(page, "Notification access",
                () -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        speedValue = statusRow(page, "GPS speed", () -> requestLocationForSpeed(null));
        sessionValue = statusRow(page, "Music", null);
        mapEventValue = statusRow(page, "Last map event", null);
        TextView log = statusRow(page, "Drive log", this::showDiagnostics);
        log.setText("View");
        log.setTextColor(ACCENT);
    }

    private void buildTestSection(LinearLayout page) {
        sectionHeader(page, "Radio tests");
        LinearLayout toggle = listRow(page, () -> {
            boolean show = testPanel.getVisibility() == View.GONE;
            testPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            testToggleValue.setText(show ? "Hide" : "Show");
        });
        toggle.addView(twoLine("Display tests", null),
                new LinearLayout.LayoutParams(0, -2, 1));
        testToggleValue = text("Show", 14, ACCENT);
        toggle.addView(testToggleValue, wrap());

        testPanel = new LinearLayout(this);
        testPanel.setOrientation(LinearLayout.VERTICAL);
        testPanel.setVisibility(View.GONE);
        page.addView(testPanel, matchWrap());
        addTestRow("Sample turn", () -> selectTestProfile("short"));
        addTestRow("Long field", () -> selectTestProfile("long"));
        addTestRow("Direction symbols", () -> selectTestProfile("arrows"));
        addTestRow("20 / 21 boundary", () -> selectTestProfile("boundary"));
        addTestRow("All-field media probe", () -> selectTestProfile("all_fields"));
        addTestRow("Arrow + boundary cycle", () -> selectTestProfile("suite_arrows"));
        addTestRow("Silent takeover", () -> {
            getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                    .putString("profile", "short").apply();
            NavNotificationListener.setEnabled(this, true);
            DiagnosticLog.info(this, "test_selected", "silent player takeover");
        });
        addTestRow("Back to navigation", () -> {
            getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                    .putString("profile", "navigation").apply();
            DiagnosticLog.info(this, "test_profile_selected", "navigation");
        });
    }

    private void addTestRow(String label, Runnable action) {
        LinearLayout row = listRow(testPanel, () -> {
            action.run();
            refresh();
        });
        row.setPadding(dp(40), dp(10), dp(24), dp(10));
        row.addView(text(label, 16, TEXT), new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void sectionHeader(LinearLayout page, String label) {
        TextView header = text(label, 14, ACCENT);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.setPadding(dp(24), dp(20), dp(24), dp(4));
        page.addView(header, matchWrap());
    }

    private LinearLayout listRow(LinearLayout parent, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(10), dp(24), dp(10));
        row.setMinimumHeight(dp(48));
        if (onClick != null) {
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(SURFACE0), null, new ColorDrawable(Color.WHITE)));
            row.setOnClickListener(v -> onClick.run());
        }
        parent.addView(row, matchWrap());
        return row;
    }

    private LinearLayout twoLine(String primary, String secondary) {
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(primary, 16, TEXT), matchWrap());
        if (secondary != null) {
            TextView sub = text(secondary, 14, SUBTEXT);
            LinearLayout.LayoutParams params = matchWrap();
            params.topMargin = dp(2);
            texts.addView(sub, params);
        }
        return texts;
    }

    // Compact read-only line: label on the left, value on the right.
    private TextView statusRow(LinearLayout page, String label, Runnable onClick) {
        LinearLayout row = listRow(page, onClick);
        row.setPadding(dp(24), dp(7), dp(24), dp(7));
        row.setMinimumHeight(0);
        row.addView(text(label, 14, SUBTEXT), wrap());
        TextView value = text(" ", 14, TEXT);
        value.setGravity(Gravity.RIGHT);
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(0, -2, 1);
        valueParams.leftMargin = dp(16);
        row.addView(value, valueParams);
        return value;
    }

    private void toggleDisplay() {
        boolean enabled = NavNotificationListener.isEnabled(this);
        if (enabled && !hasBluetoothPermission()) {
            requestBluetoothPermission(null);
            return;
        }
        if (enabled) {
            NavNotificationListener.setEnabled(this, false);
            SpeedLocationService.stop(this);
            DiagnosticLog.info(this, "display_disabled", "from main action");
        } else {
            if (!requestBluetoothPermission(null)) return;
            if (!requestLocationForSpeed(null)) return;
            DiagnosticLog.info(this, "display_enabled", "source=" + getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).getString("map_source", "auto"));
        }
        refresh();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyTestLaunch(intent);
        refresh();
    }

    private void applyTestLaunch(Intent intent) {
        if (intent == null) return;
        String requestedSource = intent.getStringExtra("map_source");
        if ("auto".equals(requestedSource) || "vela".equals(requestedSource) || "google".equals(requestedSource)) {
            if (!requestBluetoothPermission(requestedSource)) return;
            getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                    .putString("map_source", requestedSource).putString("profile", "navigation")
                    .putBoolean("enabled", true).apply();
            NavNotificationListener.refreshBluetoothPermissionState(this);
            NotificationListenerService.requestRebind(new ComponentName(this, NavNotificationListener.class));
            DiagnosticLog.info(this, "map_source_selected", requestedSource + " via app launch");
        }
        if (intent.getBooleanExtra("enable_navigation", false)) {
            if (!requestBluetoothPermission(null)) return;
            getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                    .putString("profile", "navigation").putBoolean("enabled", true).apply();
            NavNotificationListener.refreshBluetoothPermissionState(this);
            NotificationListenerService.requestRebind(new ComponentName(this, NavNotificationListener.class));
        }
        boolean maximumLength = intent.getBooleanExtra("test_maximum_length", false);
        boolean arrows = intent.getBooleanExtra("test_arrows", false);
        boolean boundary = intent.getBooleanExtra("test_boundary", false);
        boolean suite = intent.getBooleanExtra("test_suite", false);
        boolean takeover = intent.getBooleanExtra("test_silent_takeover", false);
        if (!maximumLength && !arrows && !boundary && !suite && !takeover) return;
        if (!requestBluetoothPermission(null)) return;
        String profile = maximumLength ? "long" : arrows ? "arrows" : boundary ? "boundary" : suite ? "suite_arrows" : "short";
        getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                .putString("profile", profile).putBoolean("enabled", true).apply();
        NavNotificationListener.refreshBluetoothPermissionState(this);
        NotificationListenerService.requestRebind(new ComponentName(this, NavNotificationListener.class));
    }

    private void selectTestProfile(String profile) {
        if (!requestBluetoothPermission(null)) return;
        getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                .putString("profile", profile).apply();
        NavNotificationListener.setEnabled(this, true);
        NavNotificationListener.refreshBluetoothPermissionState(this);
        DiagnosticLog.info(this, "test_profile_selected", profile);
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        if (NavNotificationListener.isEnabled(this)) {
            if (SpeedLocationService.hasLocationPermission(this)) SpeedLocationService.ensureStarted(this);
            else SpeedLocationService.stop(this);
        }
        if (observedPrefs == null) {
            observedPrefs = getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE);
            observedPrefs.registerOnSharedPreferenceChangeListener(liveStatusListener);
        }
        refresh();
    }

    @Override protected void onPause() {
        if (observedPrefs != null) {
            observedPrefs.unregisterOnSharedPreferenceChangeListener(liveStatusListener);
            observedPrefs = null;
        }
        super.onPause();
    }

    private void refresh() {
        boolean access = NavNotificationListener.hasAccess(this);
        boolean enabled = NavNotificationListener.isEnabled(this);
        boolean bluetooth = hasBluetoothPermission();
        android.content.SharedPreferences p = getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE);
        String profile = p.getString("profile", "navigation");
        String mapSource = p.getString("navigation_source", "none");
        String mapChoice = p.getString("map_source", "auto");
        String currentTitle = p.getString("navigation_title", "");
        String currentRoad = p.getString("navigation_artist", "");
        String musicPackage = p.getString("source", "none");
        String musicState = p.getString("source_state", "unknown");
        String mapEvent = p.getString("map_notification", "None yet");
        boolean syncConnected = p.getBoolean("sync_connected", false);
        boolean androidAutoConnected = p.getBoolean("android_auto_connected", false);
        boolean sessionActive = Boolean.parseBoolean(p.getString("session_active", "false"));
        String syncStatus = p.getString("sync_status", syncConnected ? "Connected" : "Not connected");
        String speedMph = p.getString("speed_mph", "");
        String speedStatus = p.getString("speed_status", SpeedLocationService.hasLocationPermission(this)
                ? "Waiting for GPS" : "Tap to allow location");
        boolean allFieldsTest = "all_fields".equals(profile);
        boolean testProfile = !"navigation".equals(profile);

        mainSwitch.setChecked(enabled);
        mainSwitch.setThumbTintList(ColorStateList.valueOf(enabled ? BASE : OVERLAY0));
        mainSwitch.setTrackTintList(ColorStateList.valueOf(enabled ? CRUST : SURFACE1));
        mainSwitchRow.setBackground(new RippleDrawable(ColorStateList.valueOf(SURFACE1),
                rounded(enabled ? ACCENT : SURFACE0, dp(28)), null));
        mainSwitchLabel.setTextColor(enabled ? BASE : TEXT);

        previewTitle.setText(nonEmpty(allFieldsTest ? "TEST TITLE" : currentTitle));
        previewRoad.setText(nonEmpty(allFieldsTest ? NavigationFormatter.rightAlign("TEST ARTIST")
                : "none".equals(mapSource) ? NavigationFormatter.rightAlign(currentRoad)
                : NavigationFormatter.withSpeed(currentRoad, speedMph)));
        if (showPage2) {
            previewTitle.setText(nonEmpty(allFieldsTest ? "TEST ALBUM" : p.getString("navigation_album", "")));
            previewRoad.setText(nonEmpty(allFieldsTest ? "TEST GENRE" : p.getString("navigation_genre", "")));
        }
        boolean dim = !enabled || !sessionActive;
        previewTitle.setTextColor(dim ? SUBTEXT : TEXT);
        previewRoad.setTextColor(dim ? SUBTEXT : TEXT);

        String state = !enabled ? "Off"
                : androidAutoConnected ? "Paused while Android Auto is connected"
                : !bluetooth ? "Bluetooth access needed. Tap the switch to grant it."
                : !access ? "Notification access needed"
                : sessionActive ? "Showing on the radio"
                : syncConnected ? "Reconnecting to the radio"
                : "Waiting for SYNC";
        String showing = allFieldsTest ? "all-field test"
                : testProfile ? "test text"
                : "none".equals(mapSource) ? "current song"
                : mapSource.toLowerCase(java.util.Locale.US).contains("google") ? "Google Maps" : "Vela Maps";
        statusLine.setText((enabled ? state + " · " + showing : state) + (showPage2 ? " · page 2" : ""));
        statusLine.setTextColor(enabled && (!bluetooth || !access) ? PEACH : SUBTEXT);

        for (int i = 0; i < SOURCE_IDS.length; i++) sourceRadios[i].setChecked(SOURCE_IDS[i].equals(mapChoice));

        syncValue.setText(syncStatus);
        accessValue.setText(access ? "Granted" : "Tap to grant");
        accessValue.setTextColor(access ? SUBTEXT : PEACH);
        speedValue.setText(speedMph.isEmpty() ? speedStatus : speedMph + " mph");
        boolean noMusicSession = "none".equals(musicPackage) || "none".equalsIgnoreCase(musicState)
                || "unknown".equalsIgnoreCase(musicState) || musicState.toLowerCase(java.util.Locale.US).contains("no active music session");
        sessionValue.setText(noMusicSession ? "Nothing playing" : shortPackage(musicPackage) + " · " + musicState);
        mapEventValue.setText(mapEvent);
    }

    private static String nonEmpty(String value) {
        return TextUtils.isEmpty(value) ? " " : value;
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private String shortPackage(String value) {
        if (value == null || value.isEmpty() || "none".equals(value) || "app".equals(value)
                || value.endsWith(".app")) return "No active player";
        if (value.contains("metrolist")) return "MetroList";
        int dot = value.lastIndexOf('.');
        return dot >= 0 ? value.substring(dot + 1) : value;
    }

    private void setMapSource(String source) {
        if (!requestBluetoothPermission(source)) return;
        if (!requestLocationForSpeed(source)) return;
        DiagnosticLog.info(this, "map_source_selected", source);
        refresh();
    }

    private boolean requestLocationForSpeed(String source) {
        if (SpeedLocationService.hasLocationPermission(this)) {
            enableDisplay(source);
            return true;
        }
        pendingEnableAfterLocationPermission = true;
        pendingMapSource = source;
        requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_LOCATION_SPEED);
        return false;
    }

    private boolean requestBluetoothPermission(String source) {
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
        pendingEnableAfterBluetoothPermission = true;
        pendingMapSource = source;
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BLUETOOTH_CONNECT);
        return false;
    }

    private void enableDisplay(String source) {
        android.content.SharedPreferences.Editor editor = getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE)
                .edit().putString("profile", "navigation");
        if (source != null) editor.putString("map_source", source);
        editor.apply();
        NavNotificationListener.setEnabled(this, true);
        NavNotificationListener.refreshBluetoothPermissionState(this);
        if (SpeedLocationService.hasLocationPermission(this)) SpeedLocationService.ensureStarted(this);
        else SpeedLocationService.stop(this);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_LOCATION_SPEED && pendingEnableAfterLocationPermission) {
            pendingEnableAfterLocationPermission = false;
            enableDisplay(pendingMapSource);
            if (!SpeedLocationService.hasLocationPermission(this)) {
                Toast.makeText(this, "Navigation is on. Allow location to show speed.", Toast.LENGTH_LONG).show();
            }
            pendingMapSource = null;
            refresh();
            return;
        }
        if (requestCode != REQUEST_BLUETOOTH_CONNECT || !pendingEnableAfterBluetoothPermission) return;
        pendingEnableAfterBluetoothPermission = false;
        if (grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestLocationForSpeed(pendingMapSource);
        } else {
            Toast.makeText(this, "Bluetooth access is needed to detect SYNC.", Toast.LENGTH_LONG).show();
            pendingMapSource = null;
        }
        refresh();
    }

    private void showDiagnostics() {
        Dialog dialog = new Dialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(24), dp(16), dp(12));
        content.setBackground(rounded(SURFACE0, dp(24)));

        TextView title = text("Drive log", 22, TEXT);
        title.setPadding(0, 0, dp(8), dp(16));
        content.addView(title, matchWrap());

        TextView log = text(DiagnosticLog.read(this), 11, SUBTEXT);
        log.setTypeface(Typeface.MONOSPACE);
        log.setGravity(Gravity.TOP | Gravity.LEFT);
        ScrollView logScroll = new ScrollView(this);
        logScroll.addView(log, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1);
        scrollParams.rightMargin = dp(8);
        content.addView(logScroll, scrollParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        TextView copy = textButton("Copy");
        copy.setOnClickListener(v -> {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("Ford navigation diagnostics", DiagnosticLog.read(this)));
            Toast.makeText(this, "Drive log copied", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        TextView close = textButton("Close");
        close.setOnClickListener(v -> dialog.dismiss());
        actions.addView(copy, wrap());
        actions.addView(close, wrap());
        LinearLayout.LayoutParams actionsParams = matchWrap();
        actionsParams.topMargin = dp(12);
        content.addView(actions, actionsParams);

        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(getResources().getDisplayMetrics().widthPixels - dp(32),
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.75f));
        }
    }

    private TextView textButton(String label) {
        TextView button = text(label, 14, ACCENT);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setPadding(dp(12), dp(10), dp(12), dp(10));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(SURFACE1), null,
                rounded(Color.WHITE, dp(20))));
        return button;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrap() { return new LinearLayout.LayoutParams(-1, -2); }
    private LinearLayout.LayoutParams wrap() { return new LinearLayout.LayoutParams(-2, -2); }
    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
}
