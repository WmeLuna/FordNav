package dev.codex.fordnavdisplay;

import android.content.ComponentName;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class NavNotificationListener extends NotificationListenerService {
    static final String PREFS = "nav_display";
    static final String ACTION_REFRESH_BLUETOOTH = "dev.codex.fordnavdisplay.REFRESH_BLUETOOTH";
    private static final String TEST_TITLE = "TEST RIGHT TURN";
    private static final String TEST_ARTIST = "NAVIGATION TEST";
    private static final String TARGET_MUSIC_PACKAGE = "com.metrolist.music";
    static final String VELA_PACKAGE = "app.vela";
    static final String VELA_CUSTOM_PACKAGE = "app.vela.catppuccin";
    static final String GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps";
    private static boolean isVelaPackage(String pkg) {
        return VELA_PACKAGE.equals(pkg) || VELA_CUSTOM_PACKAGE.equals(pkg);
    }
    private static final String CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";
    private static final String CAR_CONNECTION_STATE = "CarConnectionState";
    private static final String CAR_CONNECTION_AUTHORITY = "androidx.car.app.connection";
    private static final int CAR_CONNECTION_TYPE_PROJECTION = 2;
    private static final String ARROW_TITLE = "← ↑ → ↓ ↖ ↗ ↘ ↙";
    private static final String ARROW_ARTIST = "↶ ↷ < ^ > v";
    private static final String BOUNDARY_TITLE = "1234567890123456789X";
    private static final String BOUNDARY_ARTIST = "12345678901234567890Y";
    private static final String LONG_TITLE = "TITLE / 0123456789 / ABCDEFGHIJKLMNOPQRSTUVWXYZ / abcdefghijklmnopqrstuvwxyz / 0123456789 / ABCDEFGHIJKLMNOPQRSTUVWXYZ / abcdefghijklmnopqrstuvwxyz / END";
    private static final String LONG_ARTIST = "ARTIST / 0123456789 / ABCDEFGHIJKLMNOPQRSTUVWXYZ / abcdefghijklmnopqrstuvwxyz / 0123456789 / ABCDEFGHIJKLMNOPQRSTUVWXYZ / abcdefghijklmnopqrstuvwxyz / END";
    private static final long SESSION_HEALTH_INTERVAL_MS = 15_000;
    private static final long BLUETOOTH_RECHECK_INTERVAL_MS = 5_000;
    private static final long BLUETOOTH_DISCONNECT_CONFIRM_MS = 2_000;
    private static final long NAVIGATION_REFRESH_INTERVAL_MS = 30_000;
    private static final long NOTIFICATION_REBIND_RETRY_MS = SESSION_HEALTH_INTERVAL_MS;

    private MediaSessionManager manager;
    private MediaSession navSession;
    private MediaController musicController;
    private AudioTrack silentTrack;
    private AudioTrack standbyTrack;
    private Thread silentWriter;
    private volatile boolean silentWriterRunning;
    private SharedPreferences prefs;
    private String velaTitle, velaRoad;
    private String googleTitle, googleRoad;
    // Second Ford page (album + genre rows): trip summary per provider.
    private String[] velaTrip, googleTrip;
    private String velaNotificationKey, googleNotificationKey;
    private long velaNotificationUpdatedAt, googleNotificationUpdatedAt;
    private boolean notificationListenerConnected;
    private boolean notificationRebindScheduled;
    private boolean sessionsListenerRegistered;
    private boolean mediaKeyListenerRegistered;
    private boolean bluetoothReceiverRegistered;
    private boolean profileProxyRequested;
    private boolean confirmingBluetoothDisconnect;
    private boolean bluetoothRecheckScheduled;
    private int sessionRecoveryAttempts;
    private boolean carConnectionReceiverRegistered;
    private final ExecutorService carConnectionQuery = Executors.newSingleThreadExecutor();
    private final BroadcastReceiver carConnectionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            queryAndroidAutoConnection();
        }
    };
    private BluetoothA2dp a2dpProxy;
    private BluetoothHeadset headsetProxy;
    private BluetoothProfile leAudioProxy;
    private int lastMusicState = PlaybackState.STATE_NONE;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable silentReassert = this::restartSilentCarrier;
    private final Runnable bluetoothRecheck = new Runnable() {
        @Override public void run() {
            bluetoothRecheckScheduled = false;
            refreshSyncBluetooth();
            if (isEnabled(NavNotificationListener.this) && !bluetoothRecheckScheduled)
                scheduleBluetoothRecheck(BLUETOOTH_RECHECK_INTERVAL_MS);
        }
    };
    private final Runnable sessionHealthCheck = this::checkSessionHealth;
    private final Runnable navigationRefreshCheck = this::refreshNavigationIfQuiet;
    private final Runnable notificationRebind = new Runnable() {
        @Override public void run() {
            notificationRebindScheduled = false;
            if (!notificationListenerConnected && hasAccess(NavNotificationListener.this)) {
                DiagnosticLog.info(NavNotificationListener.this, "notification_listener_rebind_requested",
                        "retrying after Android disconnect");
                try {
                    requestRebind(new ComponentName(NavNotificationListener.this, NavNotificationListener.class));
                } catch (RuntimeException error) {
                    DiagnosticLog.error(NavNotificationListener.this,
                            "notification_listener_rebind_failed", error);
                }
                // Android can accept requestRebind without calling onListenerConnected
                // immediately. Keep retrying until the listener actually reconnects;
                // that callback removes this retry and restores the active notification snapshot.
                scheduleNotificationRebind(NOTIFICATION_REBIND_RETRY_MS);
            }
        }
    };
    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? "" : intent.getAction();
            if (ACTION_REFRESH_BLUETOOTH.equals(action) || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                refreshSyncBluetooth();
            } else {
                scheduleBluetoothRecheck(700);
            }
        }
    };
    private final BluetoothProfile.ServiceListener bluetoothProfileListener = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) a2dpProxy = (BluetoothA2dp) proxy;
            else if (profile == BluetoothProfile.HEADSET && proxy instanceof BluetoothHeadset) headsetProxy = (BluetoothHeadset) proxy;
            else if (Build.VERSION.SDK_INT >= 33 && profile == BluetoothProfile.LE_AUDIO) leAudioProxy = proxy;
            refreshSyncBluetooth();
        }
        @Override public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) a2dpProxy = null;
            else if (profile == BluetoothProfile.HEADSET) headsetProxy = null;
            else if (Build.VERSION.SDK_INT >= 33 && profile == BluetoothProfile.LE_AUDIO) leAudioProxy = null;
            profileProxyRequested = false;
            scheduleBluetoothRecheck(700);
        }
    };
    private final Runnable suiteProfileSwitch = () -> {
        SharedPreferences current = getSharedPreferences(PREFS, MODE_PRIVATE);
        String profile = current.getString("profile", "short");
        if (!isEnabled(this)) return;
        if ("suite_arrows".equals(profile)) {
            current.edit().putString("profile", "suite_boundary").apply();
        } else if ("suite_boundary".equals(profile)) {
            current.edit().putString("profile", "suite_arrows").apply();
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged = controllers -> {
        if (isEnabled(this)) bindMusicController(controllers);
    };
    private final MediaSessionManager.OnMediaKeyEventSessionChangedListener mediaKeySessionChanged =
            (packageName, token) -> {
                DiagnosticLog.info(NavNotificationListener.this, "media_key_session_changed", "package=" + packageName);
                if (navSession != null && !getPackageName().equals(packageName)) {
                    putStatus("session_active", "false");
                    scheduleSilentReassert();
                    handler.removeCallbacks(sessionHealthCheck);
                    handler.postDelayed(sessionHealthCheck, 1_500);
                }
            };

    private final MediaController.Callback musicCallback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            int newState = state == null ? PlaybackState.STATE_NONE : state.getState();
            if (newState != lastMusicState) DiagnosticLog.info(NavNotificationListener.this,
                    "music_playback_state", "package=" + (musicController == null ? "none" : musicController.getPackageName())
                            + " state=" + stateLabel(newState));
            boolean started = newState == PlaybackState.STATE_PLAYING
                    && lastMusicState != PlaybackState.STATE_PLAYING;
            lastMusicState = newState;
            updateMirroredState();
            if (started) scheduleSilentReassert();
        }
        @Override public void onMetadataChanged(MediaMetadata metadata) {
            if (isEnabled(NavNotificationListener.this)) applyNavigationMetadata();
            scheduleSilentReassert();
        }
        @Override public void onSessionDestroyed() {
            musicController = null;
            refreshControllers();
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener prefChanged = (p, key) -> {
        if ("enabled".equals(key)) {
            if (isEnabled(this)) refreshSyncBluetooth(); else {
                deactivate();
                SpeedLocationService.stop(this);
            }
        } else if ("profile".equals(key) && navSession != null) {
            applyMetadata();
        } else if ("map_source".equals(key) && navSession != null) {
            applyNavigationMetadata();
        } else if ("speed_mph".equals(key) && navSession != null) {
            applyMetadata();
        }
    };

    static boolean isEnabled(Context context) {
        Object stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getAll().get("enabled");
        if (stored instanceof Boolean) return (Boolean) stored;
        // Version 0.1 accidentally stored a String under this key when the session started.
        // Parse that value so an in-place update can recover without clearing app data.
        if (stored instanceof String) return Boolean.parseBoolean((String) stored);
        return false;
    }

    @Override public void onCreate() {
        super.onCreate();
        DiagnosticLog.installUncaughtHandler(this);
        registerBluetoothReceiver();
        startAndroidAutoMonitor();
        DiagnosticLog.info(this, "notification_listener_created", "service process started");
    }

    private void startAndroidAutoMonitor() {
        if (!carConnectionReceiverRegistered) {
            IntentFilter filter = new IntentFilter(CAR_CONNECTION_UPDATED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(carConnectionReceiver, filter, Context.RECEIVER_EXPORTED);
            else registerReceiver(carConnectionReceiver, filter);
            carConnectionReceiverRegistered = true;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("android_auto_state_known", false).apply();
        queryAndroidAutoConnection();
    }

    private void queryAndroidAutoConnection() {
        carConnectionQuery.execute(() -> {
            boolean projection = false;
            RuntimeException failure = null;
            Cursor cursor = null;
            try {
                ContentResolver resolver = getContentResolver();
                cursor = resolver.query(android.net.Uri.parse("content://" + CAR_CONNECTION_AUTHORITY),
                        new String[]{CAR_CONNECTION_STATE}, null, null, null);
                if (cursor != null) {
                    int column = cursor.getColumnIndex(CAR_CONNECTION_STATE);
                    if (column >= 0 && cursor.moveToNext()) projection = cursor.getInt(column) == CAR_CONNECTION_TYPE_PROJECTION;
                }
            } catch (RuntimeException error) {
                failure = error;
            } finally {
                if (cursor != null) cursor.close();
            }
            final boolean connected = projection;
            final RuntimeException queryFailure = failure;
            handler.post(() -> {
                if (queryFailure != null) DiagnosticLog.error(this, "android_auto_projection_query_failed", queryFailure);
                DiagnosticLog.info(this, "android_auto_projection_state", "connected=" + connected);
                updateAndroidAutoConnection(connected);
            });
        });
    }

    private void updateAndroidAutoConnection(boolean connected) {
        SharedPreferences state = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean previous = state.getBoolean("android_auto_connected", false);
        state.edit().putBoolean("android_auto_connected", connected)
                .putBoolean("android_auto_state_known", true).apply();
        if (previous != connected) {
            DiagnosticLog.info(this, "android_auto_projection_changed", "connected=" + connected);
        }
        if (connected) {
            state.edit().putString("sync_status", "Android Auto connected · display paused").apply();
            if (navSession != null) deactivate();
        } else {
            boolean syncConnected = state.getBoolean("sync_connected", false);
            String device = state.getString("sync_device", "");
            state.edit().putString("sync_status", syncConnected ? "Connected · " + device : "Not connected").apply();
            if (isEnabled(this) && syncConnected && navSession == null) activate();
        }
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply();
    }

    static void refreshBluetoothPermissionState(Context context) {
        context.sendBroadcast(new Intent(ACTION_REFRESH_BLUETOOTH).setPackage(context.getPackageName()));
    }

    static boolean hasAccess(Context context) {
        ComponentName component = new ComponentName(context, NavNotificationListener.class);
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (notifications == null) return false;
        if (Build.VERSION.SDK_INT >= 27) return notifications.isNotificationListenerAccessGranted(component);
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(component.flattenToString());
    }

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        notificationListenerConnected = true;
        NotificationListenerRecoveryReceiver.cancel(this);
        notificationRebindScheduled = false;
        handler.removeCallbacks(notificationRebind);
        DiagnosticLog.info(this, "notification_listener_connected", "Android notification listener connected");
        connectToMediaSessions();
        startSyncBluetoothMonitor();
        scheduleBluetoothRecheck(BLUETOOTH_RECHECK_INTERVAL_MS);
        refreshNavigationNotifications();
        SharedPreferences state = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (isEnabled(this) && state.getBoolean("sync_connected", false)
                && !state.getBoolean("android_auto_connected", false) && navSession == null
                && notificationListenerConnected) activate();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!isVelaPackage(pkg) && !GOOGLE_MAPS_PACKAGE.equals(pkg)) return;
        Notification notification = sbn.getNotification();
        String rawTitle = clean(notification == null || notification.extras == null ? null
                : notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        String rawText = clean(notification == null || notification.extras == null ? null
                : notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        String rawBig = clean(notification == null || notification.extras == null ? null
                : notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String rawJoined = (rawTitle + " " + rawText + " " + rawBig).trim();
        boolean navCategory = notification != null && Notification.CATEGORY_NAVIGATION.equals(notification.category);
        if (rawJoined.toLowerCase(java.util.Locale.US).contains("start your route")) {
            clearRouteFields(pkg);
            rememberNotificationKey(pkg, sbn.getKey());
            if (isEnabled(this)) applyNavigationMetadata();
        }
        if (NavigationFormatter.isRouteComplete(rawJoined)) {
            clearCompletedRoute(pkg, rawJoined);
            return;
        }
        boolean ongoing = notification != null && (notification.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        String[] fields;
        try {
            fields = extractNavigation(notification);
            fields = addVelaExitDirection(fields, notification, pkg);
        } catch (RuntimeException error) {
            DiagnosticLog.error(this, "notification_parse_failed source=" + pkg, error);
            putStatus("map_notification", "parse error: " + pkg);
            return;
        }
        if (fields == null) {
            // Avoid recording unrelated map alerts or their potentially sensitive text.
            if (navCategory) DiagnosticLog.info(this, "navigation_notification_ignored source=" + pkg,
                    "category=" + notification.category + " raw=" + notificationSummary(notification));
            else if (ongoing) DiagnosticLog.info(this, "navigation_notification_ignored source=" + pkg,
                    "category=" + notification.category);
            return;
        }
        DiagnosticLog.info(this, "navigation_notification source=" + pkg,
                "category=" + notification.category + " raw=" + notificationSummary(notification)
                        + " parsed=" + fields[0] + " / " + fields[1]);
        rememberNotificationKey(pkg, sbn.getKey());
        rememberNavigationFields(pkg, fields, rawJoined);
        rememberTrip(pkg, notification);
        handler.removeCallbacks(navigationRefreshCheck);
        handler.postDelayed(navigationRefreshCheck, NAVIGATION_REFRESH_INTERVAL_MS);
        putStatus("map_notification", isVelaPackage(pkg) ? "Vela Maps turn received" : "Google Maps turn received");
        if (isEnabled(this)) applyNavigationMetadata();
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!isVelaPackage(pkg) && !GOOGLE_MAPS_PACKAGE.equals(pkg)) return;
        String latestKey = isVelaPackage(pkg) ? velaNotificationKey : googleNotificationKey;
        if (latestKey != null && !latestKey.equals(sbn.getKey())) {
            DiagnosticLog.info(this, "navigation_notification_old_key_removed source=" + pkg,
                    "removed=" + sbn.getKey() + " active=" + latestKey);
            return;
        }
        DiagnosticLog.info(this, "navigation_notification_removed source=" + pkg, "notification key=" + sbn.getKey());
        // Providers can replace an active route notification while Android is
        // delivering its removal callback. Reconcile against the current active
        // snapshot so a late removal cannot erase the replacement instruction.
        refreshNavigationNotifications();
    }

    private static String notificationSummary(Notification n) {
        if (n == null || n.extras == null) return "no extras";
        return "title=[" + clean(n.extras.getCharSequence(Notification.EXTRA_TITLE))
                + "] text=[" + clean(n.extras.getCharSequence(Notification.EXTRA_TEXT))
                + "] big=[" + clean(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
                + "] sub=[" + clean(n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)) + "]";
    }

    private void refreshNavigationNotifications() {
        if (!notificationListenerConnected) return;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            boolean velaRouteFound = false;
            boolean googleRouteFound = false;
            if (active != null) for (StatusBarNotification sbn : active) {
                if (sbn == null) continue;
                String pkg = sbn.getPackageName();
                if (!isVelaPackage(pkg) && !GOOGLE_MAPS_PACKAGE.equals(pkg)) continue;
                Notification notification = sbn.getNotification();
                if (NavigationFormatter.isRouteComplete(notificationSummary(notification))) {
                    clearRouteFields(pkg);
                    continue;
                }
                String[] fields = extractNavigation(notification);
                if (fields == null) continue;
                fields = addVelaExitDirection(fields, notification, pkg);
                String raw = notificationSummary(notification);
                rememberNotificationKey(pkg, sbn.getKey());
                rememberNavigationFields(pkg, fields, raw);
                rememberTrip(pkg, notification);
                if (isVelaPackage(pkg)) velaRouteFound = true;
                else googleRouteFound = true;
            }
            // A process/listener reconnect can leave old in-memory instructions behind.
            // A successful active-notification snapshot is authoritative for clearing them.
            if (!velaRouteFound) {
                clearRouteFields(VELA_PACKAGE);
                velaNotificationKey = null;
                velaNotificationUpdatedAt = 0;
            }
            if (!googleRouteFound) {
                clearRouteFields(GOOGLE_MAPS_PACKAGE);
                googleNotificationKey = null;
                googleNotificationUpdatedAt = 0;
            }
            if (isEnabled(this)) applyNavigationMetadata();
            if (velaTitle != null || googleTitle != null) {
                handler.removeCallbacks(navigationRefreshCheck);
                handler.postDelayed(navigationRefreshCheck, NAVIGATION_REFRESH_INTERVAL_MS);
            }
        } catch (RuntimeException error) {
            DiagnosticLog.error(this, "active_navigation_refresh_failed", error);
            if (error instanceof SecurityException) {
                recoverFromListenerSecurityException((SecurityException) error);
            }
        }
    }

    private void recoverFromListenerSecurityException(SecurityException error) {
        notificationListenerConnected = false;
        // Recover the listener binding, but keep the current media session and
        // metadata alive until Android confirms a disconnect. Releasing it here
        // made the display disappear while the route was still active.
        DiagnosticLog.info(this, "navigation_display_recovery_started",
                "keeping display session while restarting notification listener binding");
        try {
            ComponentName component = new ComponentName(this, NavNotificationListener.class);
            NotificationListenerRecoveryReceiver.markPending(this);
            if (Build.VERSION.SDK_INT >= 34) {
                NotificationListenerService.requestUnbind(component);
            } else {
                requestUnbind();
            }
        } catch (RuntimeException unbindError) {
            DiagnosticLog.error(this, "notification_listener_unbind_failed", unbindError);
        }
        // Android may kill this service as part of unbinding it. Use an alarm
        // receiver in a fresh process to request the rebind, and retry until
        // onListenerConnected confirms that the listener is usable again.
        NotificationListenerRecoveryReceiver.schedule(this, 1_000);
    }

    private void refreshNavigationIfQuiet() {
        if (!notificationListenerConnected || !isEnabled(this)) return;
        if (velaTitle == null && googleTitle == null) return;
        String selected = getSharedPreferences(PREFS, MODE_PRIVATE).getString("map_source", "auto");
        long newest;
        if ("google".equals(selected)) newest = googleNotificationUpdatedAt;
        else if (velaTitle != null) newest = velaNotificationUpdatedAt;
        else newest = googleNotificationUpdatedAt;
        long now = SystemClock.elapsedRealtime();
        if (newest == 0 || now - newest >= NAVIGATION_REFRESH_INTERVAL_MS) refreshNavigationNotifications();
        if (notificationListenerConnected && (velaTitle != null || googleTitle != null))
            handler.postDelayed(navigationRefreshCheck, NAVIGATION_REFRESH_INTERVAL_MS);
    }

    private void scheduleNotificationRebind() {
        scheduleNotificationRebind(NOTIFICATION_REBIND_RETRY_MS);
    }

    private void scheduleNotificationRebind(long delayMs) {
        if (!hasAccess(this)) return;
        handler.removeCallbacks(notificationRebind);
        notificationRebindScheduled = true;
        handler.postDelayed(notificationRebind, delayMs);
    }

    private void rememberNotificationKey(String pkg, String key) {
        long now = SystemClock.elapsedRealtime();
        if (isVelaPackage(pkg)) { velaNotificationKey = key; velaNotificationUpdatedAt = now; }
        else { googleNotificationKey = key; googleNotificationUpdatedAt = now; }
    }

    private String[] extractNavigation(Notification n) {
        if (n == null || n.extras == null) return null;
        CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence big = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        CharSequence sub = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        String a = clean(title), b = clean(text), c = clean(big), d = clean(sub);
        String joined = (a + " " + b + " " + c + " " + d).trim();
        boolean navCategory = Notification.CATEGORY_NAVIGATION.equals(n.category);
        boolean routeLanguage = NavigationFormatter.hasTurnAndDistance(joined);
        // Vela's foreground nav service uses persistent notifications. Google Maps
        // uses the navigation category on current builds; retain a language fallback
        // for builds that omit it from the notification record.
        if (!navCategory && !(((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) && routeLanguage)) return null;
        if (a.isEmpty() && b.isEmpty() && c.isEmpty()) return null;
        // Android can redact private notification text for a listener. Do not mistake
        // the app label or a "sensitive content hidden" placeholder for a street name.
        if (!NavigationFormatter.hasInstruction(joined)) return null;
        // Subtext is excluded because it commonly carries arrival time/route
        // distance. Both providers enter the same formatter here.
        return NavigationFormatter.format(a, b, c);
    }

    /** Vela puts the current maneuver glyph in the notification large icon. Its exit text often
     * says only "Take exit" with no left/right word, so carry the glyph's branch direction into
     * the short radio title instead of dropping it. */
    private String[] addVelaExitDirection(String[] fields, Notification notification, String pkg) {
        if (fields == null || notification == null || !isVelaPackage(pkg)
                || !fields[0].contains("EXIT") || fields[0].matches(".*[<>^v]$")) return fields;
        String arrow = directionFromVelaIcon(notification);
        if (arrow == null) return fields;
        String line = fields[0];
        int maxBaseLength = NavigationFormatter.MAX_FIELD_CHARS - 2;
        if (line.length() > maxBaseLength) line = line.substring(0, maxBaseLength).trim();
        fields[0] = line + " " + arrow;
        return fields;
    }

    private String directionFromVelaIcon(Notification notification) {
        if (Build.VERSION.SDK_INT < 23) return null;
        Icon icon = notification.getLargeIcon();
        if (icon == null) return null;
        Drawable drawable;
        try { drawable = icon.loadDrawable(this); }
        catch (RuntimeException ignored) { return null; }
        if (drawable == null) return null;
        int width = drawable.getIntrinsicWidth(), height = drawable.getIntrinsicHeight();
        if (width <= 0 || height <= 0) return null;
        width = Math.min(width, 256);
        height = Math.min(height, 256);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, width, height);
            drawable.draw(canvas);
            int background = bitmap.getPixel(width / 8, height / 2);
            int center = width / 2;
            int minX = width, maxX = -1;
            int top = height / 5, bottom = height * 4 / 5;
            for (int y = top; y < bottom; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = bitmap.getPixel(x, y);
                    if (Color.alpha(pixel) < 220 || Color.red(pixel) < 205
                            || Color.green(pixel) < 205 || Color.blue(pixel) < 205) continue;
                    int difference = Math.abs(Color.red(pixel) - Color.red(background))
                            + Math.abs(Color.green(pixel) - Color.green(background))
                            + Math.abs(Color.blue(pixel) - Color.blue(background));
                    if (difference < 36) continue;
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                }
            }
            if (maxX < 0) return null;
            int leftReach = center - minX;
            int rightReach = maxX - center;
            int directionalMargin = Math.max(2, width / 24);
            if (rightReach - leftReach > directionalMargin) return ">";
            if (leftReach - rightReach > directionalMargin) return "<";
            return null;
        } finally {
            bitmap.recycle();
        }
    }

    private static String clean(CharSequence value) {
        if (value == null) return "";
        return value.toString().replace('\n', ' ').replace('\r', ' ').trim();
    }

    private void clearCompletedRoute(String pkg, String raw) {
        clearRouteFields(pkg);
        String provider = isVelaPackage(pkg) ? "Vela Maps" : "Google Maps";
        putStatus("map_notification", provider + " route completed");
        DiagnosticLog.info(this, "navigation_route_completed", "source=" + pkg + " raw=[" + raw + "]");
        if (isEnabled(this)) applyNavigationMetadata();
    }

    private void clearRouteFields(String pkg) {
        if (isVelaPackage(pkg)) { velaTitle = null; velaRoad = null; velaTrip = null; }
        else { googleTitle = null; googleRoad = null; googleTrip = null; }
    }

    /** Trip summary for Ford's second page. Title is skipped: it holds the turn distance. */
    private void rememberTrip(String pkg, Notification n) {
        if (n == null || n.extras == null) return;
        String[] trip = NavigationFormatter.tripLines(
                clean(n.extras.getCharSequence(Notification.EXTRA_TEXT)),
                clean(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)),
                clean(n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)));
        // Keep the last good summary if one update omits it.
        if (trip == null) return;
        if (isVelaPackage(pkg)) velaTrip = trip; else googleTrip = trip;
    }

    private void rememberNavigationFields(String pkg, String[] fields, String raw) {
        rememberNotificationKey(pkg, isVelaPackage(pkg) ? velaNotificationKey : googleNotificationKey);
        boolean destination = raw != null && raw.toLowerCase(java.util.Locale.US).contains("destination is on");
        if (isVelaPackage(pkg)) {
            velaTitle = fields[0];
            velaRoad = "NO ROAD INFO".equals(fields[1]) && !destination && velaRoad != null
                    ? velaRoad : fields[1];
        } else {
            googleTitle = fields[0];
            googleRoad = "NO ROAD INFO".equals(fields[1]) && !destination && googleRoad != null
                    ? googleRoad : fields[1];
        }
    }
    private void applyNavigationMetadata() {
        String selected = getSharedPreferences(PREFS, MODE_PRIVATE).getString("map_source", "auto");
        String title = null, road = null, source = "";
        String[] page2 = null;
        if (!"google".equals(selected) && velaTitle != null) { title = velaTitle; road = velaRoad; source = "Vela Maps"; page2 = velaTrip; }
        if (title == null && !"vela".equals(selected) && googleTitle != null) { title = googleTitle; road = googleRoad; source = "Google Maps"; page2 = googleTrip; }
        if (title == null) {
            String songTitle = currentMusicTitle();
            if (songTitle != null) {
                title = songTitle;
                road = currentMusicArtist();
                page2 = new String[] {
                        NavigationFormatter.fitField(currentMusicText(MediaMetadata.METADATA_KEY_ALBUM)),
                        NavigationFormatter.fitField(currentMusicText(MediaMetadata.METADATA_KEY_GENRE))};
            }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("navigation_album", page2 == null ? "" : page2[0])
                .putString("navigation_genre", page2 == null ? "" : page2[1]).apply();
        if (title == null) {
            title = "";
            road = "";
        }
        SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        e.putString("navigation_source", source.isEmpty() ? "none" : source);
        if (title == null) {
            e.putString("navigation_title", title).putString("navigation_artist", "");
        } else {
            e.putString("navigation_title", title).putString("navigation_artist", road == null ? "" : road);
        }
        e.apply();
        SharedPreferences current = getSharedPreferences(PREFS, MODE_PRIVATE);
        String nextTitle = title;
        String nextRoad = road == null ? "" : road;
        if (!nextTitle.equals(current.getString("last_logged_title", ""))
                || !nextRoad.equals(current.getString("last_logged_artist", ""))
                || !source.equals(current.getString("last_logged_map_source", ""))) {
            DiagnosticLog.info(this, "display_metadata_updated", "source=" + (source.isEmpty() ? "none" : source)
                    + " title=[" + nextTitle + "] artist=[" + nextRoad + "]");
            current.edit().putString("last_logged_title", nextTitle).putString("last_logged_artist", nextRoad)
                    .putString("last_logged_map_source", source).apply();
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("profile", "navigation").apply();
        applyMetadata();
    }

    private void connectToMediaSessions() {
        if (prefs == null) {
            prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            prefs.registerOnSharedPreferenceChangeListener(prefChanged);
        }
        if (manager == null) manager = getSystemService(MediaSessionManager.class);
        if (manager != null && !sessionsListenerRegistered && hasAccess(this)) {
            try {
                manager.addOnActiveSessionsChangedListener(sessionsChanged,
                        new ComponentName(this, NavNotificationListener.class), handler);
                sessionsListenerRegistered = true;
                manager.addOnMediaKeyEventSessionChangedListener(
                        command -> handler.post(command), mediaKeySessionChanged);
                mediaKeyListenerRegistered = true;
            } catch (SecurityException ex) {
                putStatus("source", "session access unavailable");
                DiagnosticLog.error(this, "active_session_access_failed", ex);
            }
        }
        refreshControllers();
    }

    @Override public void onListenerDisconnected() {
        notificationListenerConnected = false;
        DiagnosticLog.info(this, "notification_listener_disconnected", "service disconnected by Android");
        handler.removeCallbacks(navigationRefreshCheck);
        handler.removeCallbacks(bluetoothRecheck);
        bluetoothRecheckScheduled = false;
        if (isEnabled(this) && hasAccess(this)) {
            // A transient Binder failure/rebind must not release the synthetic
            // media session. Releasing it makes the Ford display disappear even
            // though navigation is still active; onListenerConnected refreshes
            // the current notification and restores the session if Android killed it.
            DiagnosticLog.info(this, "navigation_display_preserved_during_listener_disconnect",
                    "notification access remains granted; retaining current route and media session");
        } else {
            deactivate();
        }
        if (manager != null && sessionsListenerRegistered) {
            try { manager.removeOnActiveSessionsChangedListener(sessionsChanged); } catch (RuntimeException ignored) { }
        }
        if (manager != null && mediaKeyListenerRegistered) {
            try { manager.removeOnMediaKeyEventSessionChangedListener(mediaKeySessionChanged); } catch (RuntimeException ignored) { }
        }
        sessionsListenerRegistered = false;
        mediaKeyListenerRegistered = false;
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(prefChanged);
        manager = null;
        super.onListenerDisconnected();
        scheduleNotificationRebind();
    }

    private void activate() {
        if (!notificationListenerConnected) {
            putStatus("session_active", "false");
            putStatus("session_health", "notification_listener_reconnecting");
            return;
        }
        SharedPreferences state = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!state.getBoolean("android_auto_state_known", false)) {
            state.edit().putString("sync_status", "Checking Android Auto connection").apply();
            putStatus("session_active", "false");
            return;
        }
        if (state.getBoolean("android_auto_connected", false)) {
            state.edit().putString("sync_status", "Android Auto connected · display paused").apply();
            putStatus("session_active", "false");
            DiagnosticLog.info(this, "activation_blocked", "Android Auto projection is active");
            return;
        }
        if (!state.getBoolean("sync_connected", false)) {
            putStatus("session_active", "false");
            putStatus("session_health", "waiting_for_sync");
            return;
        }
        if (!hasAccess(this)) {
            putStatus("source", "grant notification access");
            DiagnosticLog.info(this, "activation_blocked", "notification access is not granted");
            return;
        }
        if (navSession == null) {
            navSession = new MediaSession(this, "FordNavDisplayPOC");
            navSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { forward(PlaybackState.ACTION_PLAY); }
                @Override public void onPause() { forward(PlaybackState.ACTION_PAUSE); }
                @Override public void onSkipToNext() { forward(PlaybackState.ACTION_SKIP_TO_NEXT); }
                @Override public void onSkipToPrevious() { forward(PlaybackState.ACTION_SKIP_TO_PREVIOUS); }
                @Override public void onStop() { forward(PlaybackState.ACTION_STOP); }
                @Override public void onFastForward() { forward(PlaybackState.ACTION_FAST_FORWARD); }
                @Override public void onRewind() { forward(PlaybackState.ACTION_REWIND); }
                @Override public void onSeekTo(long position) {
                    if (supports(PlaybackState.ACTION_SEEK_TO)) musicController.getTransportControls().seekTo(position);
                }
            }, handler);
        }
        refreshControllers();
        // Rebuild the display from the live route/music state on every
        // activation. Replaying stored metadata here can leave an old
        // "NAVIGATION READY / NO ACTIVE ROUTE" placeholder on the radio.
        applyNavigationMetadata();
        navSession.setActive(true);
        // A live MediaSession alone does not reliably become Android's selected
        // Bluetooth media-key/AVRCP session while a music app is playing. Keep a
        // zero-valued, no-focus media track active so the navigation session owns
        // the metadata sent to SYNC while the real music session keeps playing.
        startSilentCarrier();
        updateMirroredState();
        putStatus("session_active", "false");
        putStatus("session_health", "checking");
        sessionRecoveryAttempts = 0;
        handler.removeCallbacks(sessionHealthCheck);
        handler.postDelayed(sessionHealthCheck, 1_500);
        DiagnosticLog.info(this, "navigation_display_activated", "synthetic media session active");
    }

    private void registerBluetoothReceiver() {
        if (bluetoothReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_REFRESH_BLUETOOTH);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(bluetoothReceiver, filter);
        bluetoothReceiverRegistered = true;
    }

    private void startSyncBluetoothMonitor() {
        registerBluetoothReceiver();
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            updateSyncConnection(false, "");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth access needed").apply();
            DiagnosticLog.info(this, "sync_bluetooth_permission_missing", "BLUETOOTH_CONNECT not granted");
            return;
        }
        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            updateSyncConnection(false, "");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth off").apply();
            return;
        }
        if (!profileProxyRequested) {
            profileProxyRequested = true;
            try {
                adapter.getProfileProxy(this, bluetoothProfileListener, BluetoothProfile.A2DP);
                adapter.getProfileProxy(this, bluetoothProfileListener, BluetoothProfile.HEADSET);
                if (Build.VERSION.SDK_INT >= 33) adapter.getProfileProxy(this, bluetoothProfileListener, BluetoothProfile.LE_AUDIO);
            } catch (SecurityException error) {
                profileProxyRequested = false;
                updateSyncConnection(false, "");
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth access needed").apply();
                DiagnosticLog.error(this, "sync_bluetooth_proxy_failed", error);
                return;
            }
        }
        refreshSyncBluetooth();
    }

    private void refreshSyncBluetooth() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            updateSyncConnection(false, "");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth access needed").apply();
            return;
        }
        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            updateSyncConnection(false, "");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth off").apply();
            return;
        }
        if (!profileProxyRequested) {
            startSyncBluetoothMonitor();
            return;
        }
        try {
            String deviceName = findConnectedSyncDevice(a2dpProxy);
            if (deviceName == null) deviceName = findConnectedSyncDevice(headsetProxy);
            if (deviceName == null && Build.VERSION.SDK_INT >= 33) deviceName = findConnectedSyncDevice(leAudioProxy);
            if (deviceName == null) {
                // Profile proxies can briefly report an empty device list during a reconnect.
                // Confirm once before tearing down the session and stopping GPS updates.
                if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("sync_connected", false)
                        && !confirmingBluetoothDisconnect) {
                    confirmingBluetoothDisconnect = true;
                    scheduleBluetoothRecheck(BLUETOOTH_DISCONNECT_CONFIRM_MS);
                    return;
                }
                confirmingBluetoothDisconnect = false;
                updateSyncConnection(false, "");
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Not connected").apply();
            } else {
                confirmingBluetoothDisconnect = false;
                updateSyncConnection(true, deviceName);
                String syncStatus = getSharedPreferences(PREFS, MODE_PRIVATE)
                        .getBoolean("android_auto_connected", false)
                        ? "Android Auto connected · display paused" : "Connected · " + deviceName;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", syncStatus).apply();
            }
        } catch (SecurityException error) {
            updateSyncConnection(false, "");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sync_status", "Bluetooth access needed").apply();
            DiagnosticLog.error(this, "sync_bluetooth_query_failed", error);
        }
    }

    private String findConnectedSyncDevice(BluetoothProfile profile) {
        if (profile == null) return null;
        List<BluetoothDevice> devices = profile.getConnectedDevices();
        if (devices == null) return null;
        for (BluetoothDevice device : devices) {
            if (device == null) continue;
            String name = device.getName();
            String alias = Build.VERSION.SDK_INT >= 30 ? device.getAlias() : null;
            String candidate = alias == null || alias.trim().isEmpty() ? name : alias;
            if (candidate == null) continue;
            String normalized = candidate.toUpperCase(java.util.Locale.US);
            if (normalized.contains("SYNC") || normalized.contains("FORD") || normalized.contains("F-150")
                    || normalized.contains("F150")) return candidate;
        }
        return null;
    }

    private void scheduleBluetoothRecheck(long delayMs) {
        handler.removeCallbacks(bluetoothRecheck);
        bluetoothRecheckScheduled = false;
        if (isEnabled(this)) {
            handler.postDelayed(bluetoothRecheck, delayMs);
            bluetoothRecheckScheduled = true;
        }
    }

    private void updateSyncConnection(boolean connected, String deviceName) {
        SharedPreferences state = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean previous = state.getBoolean("sync_connected", false);
        String previousName = state.getString("sync_device", "");
        state.edit().putBoolean("sync_connected", connected).putString("sync_device", deviceName).apply();
        SpeedLocationService.syncConnectionChanged(this, connected);
        if (previous != connected || !previousName.equals(deviceName)) {
            DiagnosticLog.info(this, "sync_bluetooth_connection_changed",
                    "connected=" + connected + (deviceName.isEmpty() ? "" : " device=" + deviceName));
        }
        if (!isEnabled(this)) {
            if (navSession != null) deactivate();
            return;
        }
        if (connected) {
            if (navSession == null && notificationListenerConnected) activate();
        } else if (navSession != null) {
            deactivate();
        } else {
            putStatus("session_active", "false");
        }
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(bluetoothRecheck);
        bluetoothRecheckScheduled = false;
        if (carConnectionReceiverRegistered) {
            try { unregisterReceiver(carConnectionReceiver); } catch (RuntimeException ignored) { }
            carConnectionReceiverRegistered = false;
        }
        carConnectionQuery.shutdownNow();
        if (bluetoothReceiverRegistered) {
            try { unregisterReceiver(bluetoothReceiver); } catch (RuntimeException ignored) { }
            bluetoothReceiverRegistered = false;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) {
            try { if (a2dpProxy != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dpProxy); }
            catch (RuntimeException ignored) { }
            try { if (headsetProxy != null) adapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProxy); }
            catch (RuntimeException ignored) { }
        }
        super.onDestroy();
    }

    private void applyMetadata() {
        if (navSession == null) return;
        String profile = getSharedPreferences(PREFS, MODE_PRIVATE).getString("profile", "short");
        MediaMetadata.Builder metadata = new MediaMetadata.Builder();
        if ("navigation".equals(profile)) {
            SharedPreferences current = getSharedPreferences(PREFS, MODE_PRIVATE);
            String road = current.getString("navigation_artist", "");
            String artist = "none".equals(current.getString("navigation_source", "none"))
                    ? NavigationFormatter.rightAlign(road)
                    : NavigationFormatter.withSpeed(road, current.getString("speed_mph", ""));
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, current.getString("navigation_title", ""))
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    // Ford's second display page shows album (row 1) and genre (row 2).
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, current.getString("navigation_album", ""))
                    .putString(MediaMetadata.METADATA_KEY_GENRE, current.getString("navigation_genre", ""));
            handler.removeCallbacks(suiteProfileSwitch);
        } else if ("all_fields".equals(profile)) {
            handler.removeCallbacks(suiteProfileSwitch);
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, "TEST TITLE")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "TEST ARTIST")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "TEST ALBUM")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, "TEST ALBUM ARTIST")
                    .putString(MediaMetadata.METADATA_KEY_AUTHOR, "TEST AUTHOR")
                    .putString(MediaMetadata.METADATA_KEY_COMPILATION, "TEST COMPILATION")
                    .putString(MediaMetadata.METADATA_KEY_COMPOSER, "TEST COMPOSER")
                    .putString(MediaMetadata.METADATA_KEY_DATE, "TEST DATE")
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, "TEST DISPLAY DESC")
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, "TEST DISPLAY SUB")
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, "TEST DISPLAY TITLE")
                    .putString(MediaMetadata.METADATA_KEY_GENRE, "TEST GENRE")
                    .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "TEST MEDIA ID")
                    .putString(MediaMetadata.METADATA_KEY_MEDIA_URI, "TEST MEDIA URI")
                    .putString(MediaMetadata.METADATA_KEY_WRITER, "TEST WRITER")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 123456L)
                    .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, 17L)
                    .putLong(MediaMetadata.METADATA_KEY_DISC_NUMBER, 23L)
                    .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, 31L)
                    .putLong(MediaMetadata.METADATA_KEY_YEAR, 2044L)
                    .putLong(MediaMetadata.METADATA_KEY_BT_FOLDER_TYPE, 6L);
        } else if ("suite_arrows".equals(profile)) {
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, ARROW_TITLE)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, ARROW_ARTIST)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "");
            handler.removeCallbacks(suiteProfileSwitch);
            handler.postDelayed(suiteProfileSwitch, 20_000);
        } else if ("arrows".equals(profile)) {
            handler.removeCallbacks(suiteProfileSwitch);
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, ARROW_TITLE)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, ARROW_ARTIST)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "");
        } else if ("boundary".equals(profile) || "suite_boundary".equals(profile)) {
            handler.removeCallbacks(suiteProfileSwitch);
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, BOUNDARY_TITLE)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, BOUNDARY_ARTIST)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "");
        } else if ("long".equals(profile)) {
            handler.removeCallbacks(suiteProfileSwitch);
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, LONG_TITLE)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, LONG_ARTIST)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "");
        } else {
            handler.removeCallbacks(suiteProfileSwitch);
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, TEST_TITLE)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, TEST_ARTIST)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "");
        }
        if ("suite_boundary".equals(profile)) {
            handler.removeCallbacks(suiteProfileSwitch);
            handler.postDelayed(suiteProfileSwitch, 20_000);
        }
        navSession.setMetadata(metadata.build());
    }

    private String currentMusicTitle() {
        if (musicController == null) return null;
        try {
            MediaMetadata metadata = musicController.getMetadata();
            String title = clean(metadata == null ? null
                    : metadata.getText(MediaMetadata.METADATA_KEY_TITLE));
            return title.isEmpty() ? null : title;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String currentMusicText(String key) {
        if (musicController == null) return "";
        try {
            MediaMetadata metadata = musicController.getMetadata();
            return clean(metadata == null ? null : metadata.getText(key));
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private String currentMusicArtist() {
        if (musicController == null) return "";
        try {
            MediaMetadata metadata = musicController.getMetadata();
            return clean(metadata == null ? null
                    : metadata.getText(MediaMetadata.METADATA_KEY_ARTIST));
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private void deactivate() {
        handler.removeCallbacks(suiteProfileSwitch);
        handler.removeCallbacks(sessionHealthCheck);
        stopSilentCarrier();
        unbindMusicController();
        if (navSession != null) {
            navSession.setActive(false);
            navSession.release();
            navSession = null;
        }
        putStatus("session_active", "false");
        putStatus("session_health", "inactive");
        DiagnosticLog.info(this, "navigation_display_deactivated", "media session released");
    }

    private void startSilentCarrier() {
        if (silentTrack != null && silentTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) return;
        AudioTrack track = standbyTrack;
        if (track == null) track = createSilentTrack();
        if (track == null) return;
        standbyTrack = null;
        promoteSilentTrack(track);
        if (standbyTrack == null) standbyTrack = createSilentTrack();
    }

    private AudioTrack createSilentTrack() {
        int sampleRate = 48000;
        int minBytes = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBytes <= 0) {
            putStatus("silent_carrier", "unsupported");
            DiagnosticLog.info(this, "silent_carrier_unavailable", "AudioTrack format unsupported");
            return null;
        }
        int bufferBytes = Math.max(minBytes, 4096);
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferBytes)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                putStatus("silent_carrier", "failed to initialize");
                DiagnosticLog.info(this, "silent_carrier_unavailable", "AudioTrack failed to initialize");
                return null;
            }
            track.setVolume(1.0f);
            return track;
        } catch (RuntimeException error) {
            if (track != null) track.release();
            putStatus("silent_carrier", "failed to create");
            DiagnosticLog.error(this, "silent_carrier_create_failed", error);
            return null;
        }
    }

    private void promoteSilentTrack(AudioTrack track) {
        // Keep the track unmuted so AudioPlaybackMonitor treats this UID as active.
        // The PCM buffer itself contains only zeros, and no audio focus is requested.
        AudioTrack previousTrack = silentTrack;
        Thread previousWriter = silentWriter;
        try {
            track.play();
        } catch (RuntimeException error) {
            track.release();
            putStatus("silent_carrier", "failed to start");
            DiagnosticLog.error(this, "silent_carrier_start_failed", error);
            return;
        }
        silentTrack = track;
        silentWriterRunning = true;
        silentWriter = new Thread(() -> {
            short[] silence = new short[2048];
            while (silentWriterRunning && silentTrack == track) {
                int written;
                try {
                    written = track.write(silence, 0, silence.length, AudioTrack.WRITE_BLOCKING);
                } catch (RuntimeException error) {
                    DiagnosticLog.error(this, "silent_carrier_write_failed", error);
                    break;
                }
                if (written < 0) {
                    DiagnosticLog.info(this, "silent_carrier_write_stopped", "AudioTrack.write returned " + written);
                    break;
                }
                if (written == 0) Thread.yield();
            }
            if (silentTrack == track) {
                silentWriterRunning = false;
                handler.post(() -> {
                    if (navSession != null) handler.removeCallbacks(sessionHealthCheck);
                    if (navSession != null) handler.post(sessionHealthCheck);
                });
            }
        }, "FordNavSilentCarrier");
        silentWriter.setDaemon(true);
        silentWriter.start();
        // Keep the old AudioTrack initialized as a standby. On the next takeover, play()
        // promotes this ready track without waiting for AudioTrack construction.
        if (previousTrack != null) {
            try { previousTrack.pause(); } catch (RuntimeException ignored) { }
            try { previousTrack.flush(); } catch (RuntimeException ignored) { }
            standbyTrack = previousTrack;
        }
        if (previousWriter != null && previousWriter != Thread.currentThread()) {
            try { previousWriter.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        putStatus("silent_carrier", "running zero-valued PCM; no audio focus");
        DiagnosticLog.info(this, "silent_carrier_running", "zero-valued media PCM; no audio focus request");
    }

    private void stopSilentCarrier() {
        handler.removeCallbacks(silentReassert);
        releaseSilentTrack();
        AudioTrack standby = standbyTrack;
        standbyTrack = null;
        if (standby != null) releaseTrack(standby);
        putStatus("silent_carrier", "off");
    }

    private void scheduleSilentReassert() {
        if (navSession == null) return;
        handler.removeCallbacks(silentReassert);
        silentReassert.run();
    }

    private void restartSilentCarrier() {
        if (navSession == null) return;
        AudioTrack next = standbyTrack;
        if (next == null) next = createSilentTrack();
        if (next == null) return;
        standbyTrack = null;
        promoteSilentTrack(next);
    }

    private void releaseSilentTrack() {
        silentWriterRunning = false;
        AudioTrack track = silentTrack;
        silentTrack = null;
        if (track != null) releaseTrack(track);
        Thread writer = silentWriter;
        silentWriter = null;
        if (writer != null && writer != Thread.currentThread()) {
            try { writer.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static void releaseTrack(AudioTrack track) {
        try { track.pause(); } catch (RuntimeException ignored) { }
        try { track.flush(); } catch (RuntimeException ignored) { }
        track.release();
    }

    private void refreshControllers() {
        if (manager == null) return;
        try {
            List<MediaController> controllers = manager.getActiveSessions(
                    new ComponentName(this, NavNotificationListener.class));
            bindMusicController(controllers);
        } catch (SecurityException ex) {
            putStatus("source", "session access unavailable");
        }
    }

    private void bindMusicController(List<MediaController> controllers) {
        MediaController selected = null;
        for (MediaController candidate : controllers) {
            if (getPackageName().equals(candidate.getPackageName())) continue;
            if (TARGET_MUSIC_PACKAGE.equals(candidate.getPackageName())) {
                selected = candidate;
                break;
            }
        }
        if (selected == null) for (MediaController candidate : controllers) {
            if (getPackageName().equals(candidate.getPackageName())) continue;
            PlaybackState state = candidate.getPlaybackState();
            if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                selected = candidate;
                break;
            }
            if (selected == null) selected = candidate;
        }
        if (selected == musicController) {
            updateMirroredState();
            return;
        }
        unbindMusicController();
        musicController = selected;
        if (musicController != null) {
            PlaybackState selectedState = musicController.getPlaybackState();
            lastMusicState = selectedState == null ? PlaybackState.STATE_NONE : selectedState.getState();
            musicController.registerCallback(musicCallback, handler);
            putStatus("source", musicController.getPackageName());
            if (lastMusicState == PlaybackState.STATE_PLAYING) scheduleSilentReassert();
        } else {
            lastMusicState = PlaybackState.STATE_NONE;
            putStatus("source", "none");
        }
        if (isEnabled(this)) applyNavigationMetadata();
        updateMirroredState();
    }

    private void unbindMusicController() {
        if (musicController != null) {
            try { musicController.unregisterCallback(musicCallback); } catch (RuntimeException ignored) { }
            musicController = null;
        }
    }

    private void updateMirroredState() {
        if (navSession == null) return;
        PlaybackState source = musicController == null ? null : musicController.getPlaybackState();
        // The zero-PCM carrier is deliberately our active media playback. Keep
        // the synthetic session in an active playback state even when MetroList
        // is paused or absent, or Android can drop it from AVRCP selection.
        long actions = source == null ? PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                : source.getActions() | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE;
        navSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build());
        putStatus("source_state", source == null ? "no active music session · nav carrier playing"
                : stateLabel(source.getState()) + " · nav carrier playing");
    }

    private void checkSessionHealth() {
        if (navSession == null || !isEnabled(this)) return;

        // Re-query the connected profiles as well as listening for broadcasts;
        // some head units miss or delay a disconnect/reconnect transition.
        refreshSyncBluetooth();
        if (navSession == null) return;

        SharedPreferences state = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!state.getBoolean("sync_connected", false)
                || state.getBoolean("android_auto_connected", false)) {
            deactivate();
            return;
        }

        boolean sessionActive = navSession.isActive();
        boolean carrierPlaying = silentTrack != null
                && silentTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                && silentWriter != null && silentWriter.isAlive() && silentWriterRunning;
        boolean selected = sessionActive && carrierPlaying;
        String selectedBy = "track-only";
        if (Build.VERSION.SDK_INT >= 33 && manager != null) {
            try {
                android.media.session.MediaSession.Token current = manager.getMediaKeyEventSession();
                selected = selected && current != null && current.equals(navSession.getSessionToken());
                selectedBy = current == null ? "none" : manager.getMediaKeyEventSessionPackageName();
            } catch (SecurityException error) {
                selected = false;
                selectedBy = "permission-error";
                DiagnosticLog.error(this, "media_key_session_query_failed", error);
            }
        }

        if (!sessionActive) navSession.setActive(true);
        if (!carrierPlaying || !selected) {
            String reason = "sessionActive=" + sessionActive + " carrierPlaying=" + carrierPlaying
                    + " selected=" + selected + " selectedBy=" + selectedBy;
            DiagnosticLog.info(this, "session_health_recovery", reason);
            if (!carrierPlaying || !selected) restartSilentCarrier();
            if (navSession != null) {
                applyMetadata();
                updateMirroredState();
                putStatus("session_active", "false");
                putStatus("session_health", "restoring");
                long retryDelay = Math.min(24_000L, 1_500L << Math.min(sessionRecoveryAttempts++, 4));
                handler.postDelayed(sessionHealthCheck, retryDelay);
            }
        } else {
            sessionRecoveryAttempts = 0;
            putStatus("session_active", "true");
            putStatus("session_health", "healthy");
            handler.postDelayed(sessionHealthCheck, SESSION_HEALTH_INTERVAL_MS);
        }
    }

    private void forward(long action) {
        MediaController target = musicController;
        if (target == null) return;
        PlaybackState current = target.getPlaybackState();
        long allowed = action;
        if (action == PlaybackState.ACTION_PLAY || action == PlaybackState.ACTION_PAUSE) {
            allowed |= PlaybackState.ACTION_PLAY_PAUSE;
        }
        if (current != null && (current.getActions() & allowed) == 0) return;
        MediaController.TransportControls controls = target.getTransportControls();
        if (action == PlaybackState.ACTION_PLAY) controls.play();
        else if (action == PlaybackState.ACTION_PAUSE) controls.pause();
        else if (action == PlaybackState.ACTION_SKIP_TO_NEXT) controls.skipToNext();
        else if (action == PlaybackState.ACTION_SKIP_TO_PREVIOUS) controls.skipToPrevious();
        else if (action == PlaybackState.ACTION_STOP) controls.stop();
        else if (action == PlaybackState.ACTION_FAST_FORWARD) controls.fastForward();
        else if (action == PlaybackState.ACTION_REWIND) controls.rewind();
    }

    private boolean supports(long action) {
        if (musicController == null) return false;
        PlaybackState state = musicController.getPlaybackState();
        return state != null && (state.getActions() & action) != 0;
    }

    private String stateLabel(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_NONE: return "none";
            default: return "state " + state;
        }
    }

    private void putStatus(String key, String value) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(key, value).apply();
    }
}
